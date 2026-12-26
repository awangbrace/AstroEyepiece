package com.astro.eyepiece.recorder

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.Closeable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class Mp4RecordingStats(
    val framesEncoded: Int = 0,
    val framesDropped: Int = 0,
    val elapsedSec: Float = 0f,
    val fileName: String = ""
)

/**
 * Hardware-accelerated H.264 MediaCodec + MediaMuxer MP4 recorder that encodes live NV21 frames
 * directly into MediaStore Movies/AstroEyepiece without blocking the UVC preview callback.
 */
class Mp4VideoRecorder(private val context: Context) : Closeable {

    private val encoderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AstroMp4Encoder").apply { priority = Thread.NORM_PRIORITY }
    }
    private val recording = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val framesEncoded = AtomicInteger(0)
    private val framesDropped = AtomicInteger(0)

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private var usePlanarI420 = false
    private var encWidth = 0
    private var encHeight = 0
    @Volatile
    private var startTimeNs = 0L
    private var activeUri: Uri? = null
    private var activePfd: ParcelFileDescriptor? = null
    @Volatile
    private var activeFileName = ""
    private var yuvScratch = ByteArray(0)

    fun isRecording(): Boolean = recording.get()

    fun getStats(): Mp4RecordingStats {
        val elapsed = if (recording.get() && startTimeNs > 0L) {
            ((System.nanoTime() - startTimeNs) / 1_000_000_000.0).toFloat().coerceAtLeast(0f)
        } else 0f
        return Mp4RecordingStats(
            framesEncoded = framesEncoded.get(),
            framesDropped = framesDropped.get(),
            elapsedSec = elapsed,
            fileName = activeFileName
        )
    }

    @Suppress("DEPRECATION")
    fun start(width: Int, height: Int, fps: Int = 30): String? {
        if (recording.get()) return activeFileName
        val alignedW = width and 1.inv()
        val alignedH = height and 1.inv()
        if (alignedW < 64 || alignedH < 64) return null

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Astro_$stamp.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/AstroEyepiece")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
        if (pfd == null) {
            context.contentResolver.delete(uri, null, null)
            return null
        }

        var createdCodec: MediaCodec? = null
        var createdMuxer: MediaMuxer? = null
        return try {
            val (codecName, colorFormat) = selectAvcEncoderColorFormat()
            usePlanarI420 = (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, alignedW, alignedH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                val bitRate = (alignedW.toLong() * alignedH.toLong() * 8L).coerceIn(4_000_000L, 20_000_000L).toInt()
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(10, 60))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val mc = if (codecName != null) {
                MediaCodec.createByCodecName(codecName)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            createdCodec = mc
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            mc.start()

            val mm = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            createdMuxer = mm

            codec = mc
            muxer = mm
            trackIndex = -1
            muxerStarted = false
            encWidth = alignedW
            encHeight = alignedH
            startTimeNs = System.nanoTime()
            activeUri = uri
            activePfd = pfd
            activeFileName = fileName
            framesEncoded.set(0)
            framesDropped.set(0)
            recording.set(true)
            fileName
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start MediaCodec MP4 recorder: ${e.message}", e)
            runCatching { createdCodec?.stop() }
            runCatching { createdCodec?.release() }
            runCatching { createdMuxer?.release() }
            runCatching { pfd.close() }
            context.contentResolver.delete(uri, null, null)
            null
        }
    }

    fun enqueueNv21Frame(nv21: ByteArray, width: Int, height: Int) {
        if (!recording.get()) return
        if (width < encWidth || height < encHeight) return
        if (!busy.compareAndSet(false, true)) {
            framesDropped.incrementAndGet()
            return
        }
        val frameCopy = nv21.copyOf(width * height * 3 / 2)
        val ptsUs = ((System.nanoTime() - startTimeNs) / 1000L).coerceAtLeast(0L)
        encoderExecutor.execute {
            try {
                if (recording.get()) {
                    encodeFrameInternal(frameCopy, width, height, ptsUs)
                }
            } catch (e: Exception) {
                Log.w(TAG, "MP4 frame encode error: ${e.message}")
            } finally {
                busy.set(false)
            }
        }
    }

    fun stop(): Mp4RecordingStats {
        if (!recording.compareAndSet(true, false)) {
            return getStats()
        }
        val elapsed = if (startTimeNs > 0L) {
            ((System.nanoTime() - startTimeNs) / 1_000_000_000.0).toFloat().coerceAtLeast(0f)
        } else 0f
        val finalStats = Mp4RecordingStats(
            framesEncoded = framesEncoded.get(),
            framesDropped = framesDropped.get(),
            elapsedSec = elapsed,
            fileName = activeFileName
        )
        val mc = codec
        val mm = muxer
        val pfd = activePfd
        val uri = activeUri
        codec = null
        muxer = null
        activePfd = null
        activeUri = null

        encoderExecutor.execute {
            try {
                if (mc != null) {
                    var eosQueued = false
                    for (attempt in 0 until 3) {
                        val inIdx = mc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                            break
                        }
                        drainEncoder(mc, mm, endOfStream = false)
                    }
                    drainEncoder(mc, mm, endOfStream = eosQueued)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Drain on stop warning: ${e.message}")
            } finally {
                runCatching { mc?.stop() }
                runCatching { mc?.release() }
                if (muxerStarted) {
                    runCatching { mm?.stop() }
                }
                runCatching { mm?.release() }
                runCatching { pfd?.close() }
                if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        context.contentResolver.update(uri, done, null, null)
                    }
                }
            }
        }
        return finalStats
    }

    private fun encodeFrameInternal(nv21: ByteArray, srcW: Int, srcH: Int, ptsUs: Long) {
        val mc = codec ?: return
        val mm = muxer ?: return
        val yuvSize = encWidth * encHeight * 3 / 2
        if (yuvScratch.size != yuvSize) {
            yuvScratch = ByteArray(yuvSize)
        }
        convertNv21ToEncoderYuv(nv21, srcW, srcH, yuvScratch, encWidth, encHeight, usePlanarI420)

        val inputIndex = mc.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            val inputBuffer = mc.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                val copyLen = minOf(inputBuffer.remaining(), yuvSize)
                inputBuffer.put(yuvScratch, 0, copyLen)
                mc.queueInputBuffer(inputIndex, 0, copyLen, ptsUs, 0)
                framesEncoded.incrementAndGet()
            }
        } else {
            framesDropped.incrementAndGet()
        }
        drainEncoder(mc, mm, endOfStream = false)
    }

    private fun drainEncoder(mc: MediaCodec, mm: MediaMuxer?, endOfStream: Boolean) {
        val bufferInfo = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        val eosDeadlineNs = if (endOfStream) System.nanoTime() + EOS_DRAIN_TIMEOUT_NS else 0L
        var emptyTries = 0
        while (true) {
            val outIndex = mc.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    emptyTries++
                    if (emptyTries >= EOS_MAX_EMPTY_TRIES || System.nanoTime() >= eosDeadlineNs) {
                        Log.w(TAG, "EOS drain timed out after $emptyTries tries; finalizing muxer")
                        break
                    }
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted && mm != null) {
                        trackIndex = mm.addTrack(mc.outputFormat)
                        mm.start()
                        muxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    emptyTries = 0
                    val outBuf = mc.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (muxerStarted && trackIndex >= 0 && mm != null) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            mm.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                    }
                    mc.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
                else -> break
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun selectAvcEncoderColorFormat(): Pair<String?, Int> {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }) continue
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull() ?: continue
            val fmts = caps.colorFormats
            if (fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
                return info.name to MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            }
            if (fmts.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
                return info.name to MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            }
        }
        return null to MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
    }

    private fun convertNv21ToEncoderYuv(
        nv21: ByteArray,
        srcW: Int,
        srcH: Int,
        dst: ByteArray,
        dstW: Int,
        dstH: Int,
        planarI420: Boolean
    ) {
        // Copy Y plane
        if (srcW == dstW && srcH == dstH) {
            System.arraycopy(nv21, 0, dst, 0, dstW * dstH)
        } else {
            for (y in 0 until dstH) {
                System.arraycopy(nv21, y * srcW, dst, y * dstW, dstW)
            }
        }
        val srcUvBase = srcW * srcH
        val dstUvBase = dstW * dstH
        val halfH = dstH / 2
        val halfW = dstW / 2

        if (!planarI420) {
            // NV21 (V, U) -> NV12 (U, V)
            var outPos = dstUvBase
            for (y in 0 until halfH) {
                var inPos = srcUvBase + y * srcW
                for (x in 0 until halfW) {
                    val v = nv21[inPos]
                    val u = nv21[inPos + 1]
                    dst[outPos] = u
                    dst[outPos + 1] = v
                    inPos += 2
                    outPos += 2
                }
            }
        } else {
            // NV21 (V, U) -> I420 (all U then all V)
            var uPos = dstUvBase
            var vPos = dstUvBase + halfW * halfH
            for (y in 0 until halfH) {
                var inPos = srcUvBase + y * srcW
                for (x in 0 until halfW) {
                    dst[vPos++] = nv21[inPos]
                    dst[uPos++] = nv21[inPos + 1]
                    inPos += 2
                }
            }
        }
    }

    override fun close() {
        stop()
        encoderExecutor.shutdown()
    }

    companion object {
        private const val TAG = "Mp4VideoRecorder"
        private const val EOS_DRAIN_TIMEOUT_NS = 2_000_000_000L
        private const val EOS_MAX_EMPTY_TRIES = 100
    }
}
