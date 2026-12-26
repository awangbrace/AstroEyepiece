package com.astro.eyepiece.recorder

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

enum class SerColorId(val nativeValue: Int) {
    MONO(0),
    BAYER_RGGB(8),
    BAYER_GRBG(9),
    BAYER_GBRG(10),
    BAYER_BGGR(11),
    RGB(100),
    BGR(101)
}

data class SerRecordingConfig(
    val width: Int,
    val height: Int,
    val pixelDepthPerPlane: Int = 8,
    val colorId: SerColorId = SerColorId.RGB,
    val ringBufferSlots: Int = 24,
    val writeUtcTrailer: Boolean = true,
    val observer: String = "AndroidAstro",
    val instrument: String = "UVC Electronic Eyepiece",
    val telescope: String = ""
)

data class SerRecordingStats(
    val framesEnqueued: Long = 0L,
    val framesWritten: Long = 0L,
    val framesDropped: Long = 0L,
    val bytesWritten: Long = 0L,
    val isRecording: Boolean = false
)

/**
 * Kotlin JNI wrapper around the asynchronous ring-buffer SER v3 lossless astronomy video writer.
 * Uses a read-write lock around nativeHandle to prevent use-after-free when stopping/closing.
 */
class SerRecorderBridge : Closeable {

    private val nativeHandle = AtomicLong(nativeCreate())
    private val handleLock = ReentrantReadWriteLock()

    private inline fun <T> withNativeHandle(default: T, block: (Long) -> T): T {
        return handleLock.read {
            val h = nativeHandle.get()
            if (h == 0L) default else block(h)
        }
    }

    fun startWithPath(filePath: String, config: SerRecordingConfig): Boolean {
        return withNativeHandle(false) { h ->
            nativeOpenPath(
                h, filePath,
                config.width, config.height, config.pixelDepthPerPlane, config.colorId.nativeValue,
                config.ringBufferSlots, config.writeUtcTrailer,
                config.observer, config.instrument, config.telescope
            )
        }
    }

    fun startWithFileDescriptor(pfd: ParcelFileDescriptor, config: SerRecordingConfig): Boolean {
        return withNativeHandle(false) { h ->
            nativeOpenFd(
                h, pfd.fd,
                config.width, config.height, config.pixelDepthPerPlane, config.colorId.nativeValue,
                config.ringBufferSlots, config.writeUtcTrailer,
                config.observer, config.instrument, config.telescope
            )
        }
    }

    /** Enqueue a pre-formatted frame (MONO / BAYER / RGB8 / RGB16) from a direct ByteBuffer. */
    fun enqueueRawFrame(directBuffer: ByteBuffer, byteSize: Int = directBuffer.remaining()): Boolean {
        require(directBuffer.isDirect) { "directBuffer must be allocated with ByteBuffer.allocateDirect" }
        return withNativeHandle(false) { h ->
            nativeEnqueueRawFrame(h, directBuffer, byteSize)
        }
    }

    /** Enqueue a UVC YUYV (4:2:2) direct ByteBuffer, converted to RGB8 directly inside the native ring slot. */
    fun enqueueYuyvAsRgb8(yuyvDirectBuffer: ByteBuffer, byteSize: Int = yuyvDirectBuffer.remaining()): Boolean {
        require(yuyvDirectBuffer.isDirect) { "yuyvDirectBuffer must be allocated with ByteBuffer.allocateDirect" }
        return withNativeHandle(false) { h ->
            nativeEnqueueYuyvAsRgb8(h, yuyvDirectBuffer, byteSize)
        }
    }

    fun enqueueNv21AsRgb8(nv21: ByteArray, byteSize: Int = nv21.size): Boolean {
        return withNativeHandle(false) { h ->
            nativeEnqueueNv21AsRgb8(h, nv21, byteSize)
        }
    }

    fun getStats(): SerRecordingStats {
        val statsScratch = LongArray(5)
        return withNativeHandle(SerRecordingStats()) { h ->
            nativeGetStats(h, statsScratch)
            SerRecordingStats(
                framesEnqueued = statsScratch[0],
                framesWritten = statsScratch[1],
                framesDropped = statsScratch[2],
                bytesWritten = statsScratch[3],
                isRecording = statsScratch[4] != 0L
            )
        }
    }

    /** Flushes pending frames, appends SER v3 UTC trailer, and back-patches FrameCount. */
    fun stop() {
        withNativeHandle(Unit) { h ->
            nativeClose(h)
        }
    }

    override fun close() {
        handleLock.write {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                nativeDestroy(handle)
            }
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeOpenPath(
        handle: Long, filePath: String,
        width: Int, height: Int, pixelDepth: Int, colorId: Int,
        ringSlots: Int, writeTrailer: Boolean,
        observer: String, instrument: String, telescope: String
    ): Boolean
    private external fun nativeOpenFd(
        handle: Long, posixFd: Int,
        width: Int, height: Int, pixelDepth: Int, colorId: Int,
        ringSlots: Int, writeTrailer: Boolean,
        observer: String, instrument: String, telescope: String
    ): Boolean
    private external fun nativeEnqueueRawFrame(handle: Long, directBuffer: ByteBuffer, byteSize: Int): Boolean
    private external fun nativeEnqueueYuyvAsRgb8(handle: Long, yuyvDirectBuffer: ByteBuffer, byteSize: Int): Boolean
    private external fun nativeClose(handle: Long)
    private external fun nativeGetStats(handle: Long, outStats: LongArray)

    private external fun nativeEnqueueNv21AsRgb8(handle: Long, nv21: ByteArray, byteSize: Int): Boolean

    companion object {
        init {
            System.loadLibrary("astro_isp")
        }
    }
}
