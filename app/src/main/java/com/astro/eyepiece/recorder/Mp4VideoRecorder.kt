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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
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

    private class EncoderSession(
        val codec: MediaCodec,
        val muxer: MediaMuxer,
        val pfd: ParcelFileDescriptor,
        val uri: Uri,
        val fileName: String,
        val encWidth: Int,
        val encHeight: Int,
        val usePlanarI420: Boolean,
        val startTimeNs: Long
    ) {
        val active = AtomicBoolean(true)
        val busy = AtomicBoolean(false)
        val framesEncoded = AtomicInteger(0)
        val framesDropped = AtomicInteger(0)
        var trackIndex = -1
        var muxerStarted = false
        var frameScratch = ByteArray(0)
        var yuvScratch = ByteArray(0)
    }

    private val encoderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AstroMp4Encoder").apply { priority = Thread.NORM_PRIORITY }
    }

    @Volatile
    private var closed = false

    @Volatile
    private var activeSession: EncoderSession? = null

    @Volatile
    private var lastStats = Mp4RecordingStats()

    fun isRecording(): Boolean = activeSession?.active?.get() == true

    fun getStats(): Mp4RecordingStats {
        val session = activeSession ?: return lastStats
        val elapsed = ((System.nanoTime() - session.startTimeNs) / 1_000_000_000.0)
            .toFloat().coerceAtLeast(0f)
        return Mp4RecordingStats(
            framesEncoded = session.framesEncoded.get(),
            framesDropped = session.framesDropped.get(),
            elapsedSec = elapsed,
            fileName = session.fileName
        )
    }

    @Suppress("DEPRECATION")
    fun start(width: Int, height: Int, fps: Int = 30): String? {
        if (closed) return null
        activeSession?.let { if (it.active.get()) return it.fileName }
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
            val usePlanarI420 = (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)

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

            val session = EncoderSession(
                codec = mc,
                muxer = mm,
                pfd = pfd,
                uri = uri,
                fileName = fileName,
                encWidth = alignedW,
                encHeight = alignedH,
                usePlanarI420 = usePlanarI420,
                startTimeNs = System.nanoTime()
            )
            activeSession = session
            lastStats = Mp4RecordingStats(fileName = fileName)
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
        if (closed) return
        val session = activeSession ?: return
        if (!session.active.get()) return
        if (width < session.encWidth || height < session.encHeight) return
        if (!session.busy.compareAndSet(false, true)) {
            session.framesDropped.incrementAndGet()
            return
        }
        val frameSize = width * height * 3 / 2
        if (nv21.size < frameSize) {
            session.busy.set(false)
            return
        }
        if (session.frameScratch.size != frameSize) {
            session.frameScratch = ByteArray(frameSize)
        }
        System.arraycopy(nv21, 0, session.frameScratch, 0, frameSize)
        val ptsUs = ((System.nanoTime() - session.startTimeNs) / 1000L).coerceAtLeast(0L)
        try {
            encoderExecutor.execute {
                try {
                    if (session.active.get()) {
                        encodeFrameInternal(session, width, height, ptsUs)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "MP4 frame encode error: ${e.message}")
                } finally {
                    session.busy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            session.busy.set(false)
        }
    }

    fun stop(): Mp4RecordingStats {
        val session = activeSession ?: return lastStats
        if (!session.active.compareAndSet(true, false)) {
            return lastStats
        }
        val elapsed = ((System.nanoTime() - session.startTimeNs) / 1_000_000_000.0)
            .toFloat().coerceAtLeast(0f)
        val finalStats = Mp4RecordingStats(
            framesEncoded = session.framesEncoded.get(),
            framesDropped = session.framesDropped.get(),
            elapsedSec = elapsed,
            fileName = session.fileName
        )
        lastStats = finalStats
        activeSession = null

        val finalizeTask = Runnable {
            try {
                var eosQueued = false
                for (attempt in 0 until 3) {
                    val inIdx = session.codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        session.codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosQueued = true
                        break
                    }
                    drainEncoder(session, endOfStream = false)
                }
                drainEncoder(session, endOfStream = eosQueued)
            } catch (e: Exception) {
                Log.w(TAG, "Drain on stop warning: ${e.message}")
            } finally {
                runCatching { session.codec.stop() }
                runCatching { session.codec.release() }
                if (session.muxerStarted) {
                    runCatching { session.muxer.stop() }
                }
                runCatching { session.muxer.release() }
                runCatching { session.pfd.close() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        context.contentResolver.update(session.uri, done, null, null)
                    }
                }
            }
        }
        try {
            encoderExecutor.execute(finalizeTask)
        } catch (_: RejectedExecutionException) {
            finalizeTask.run()
        }
        return finalStats
    }

    private fun encodeFrameInternal(session: EncoderSession, srcW: Int, srcH: Int, ptsUs: Long) {
        val yuvSize = session.encWidth * session.encHeight * 3 / 2
        if (session.yuvScratch.size != yuvSize) {
            session.yuvScratch = ByteArray(yuvSize)
        }
        convertNv21ToEncoderYuv(
            session.frameScratch,
            srcW,
            srcH,
            session.yuvScratch,
            session.encWidth,
            session.encHeight,
            session.usePlanarI420
        )

        val inputIndex = session.codec.dequeueInputBuffer(10_000)
        if (inputIndex >= 0) {
            val inputBuffer = session.codec.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                val copyLen = minOf(inputBuffer.remaining(), yuvSize)
                inputBuffer.put(session.yuvScratch, 0, copyLen)
                session.codec.queueInputBuffer(inputIndex, 0, copyLen, ptsUs, 0)
                session.framesEncoded.incrementAndGet()
            }
        } else {
            session.framesDropped.incrementAndGet()
        }
        drainEncoder(session, endOfStream = false)
    }

    private fun drainEncoder(session: EncoderSession, endOfStream: Boolean) {
        val bufferInfo = MediaCodec.BufferInfo()
        val timeoutUs = if (endOfStream) 10_000L else 0L
        val eosDeadlineNs = if (endOfStream) System.nanoTime() + EOS_DRAIN_TIMEOUT_NS else 0L
        var emptyTries = 0
        while (true) {
            val outIndex = session.codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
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
                    if (!session.muxerStarted) {
                        session.trackIndex = session.muxer.addTrack(session.codec.outputFormat)
                        session.muxer.start()
                        session.muxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    emptyTries = 0
                    val outBuf = session.codec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0 && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (session.muxerStarted && session.trackIndex >= 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            session.muxer.writeSampleData(session.trackIndex, outBuf, bufferInfo)
                        }
                    }
                    session.codec.releaseOutputBuffer(outIndex, false)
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
        closed = true
        stop()
        encoderExecutor.shutdown()
        runCatching { encoderExecutor.awaitTermination(1200L, TimeUnit.MILLISECONDS) }
    }

    companion object {
        private const val TAG = "Mp4VideoRecorder"
        private const val EOS_DRAIN_TIMEOUT_NS = 2_000_000_000L
        private const val EOS_MAX_EMPTY_TRIES = 100
    }
}
