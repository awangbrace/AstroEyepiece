package com.astro.eyepiece.isp

import android.graphics.Bitmap
import android.opengl.GLES30
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

data class StackConfig(
    val starSigmaThreshold: Float = 5.0f,
    val maxStarsForAlign: Int = 25,
    val minStarsRequired: Int = 6,
    val maxAllowedFwhm: Float = 8.0f,
    val matchTolerancePx: Float = 2.5f
)

data class StackStats(
    val framesAccepted: Int = 0,
    val framesRejected: Int = 0,
    val lastStarsFound: Int = 0,
    val inliers: Int = 0,
    val lastFwhm: Float = 0f,
    val dx: Float = 0f,
    val dy: Float = 0f,
    val thetaDeg: Float = 0f
)

data class MtfStretchParams(
    val blackPoint: Float = 0f,
    val midtones: Float = 0.5f,
    val whitePoint: Float = 1f
)

data class FocusRoiResult(
    val bitmap: Bitmap,
    val fwhmPx: Float,
    val edgeSharpness: Float,
    val peakLuma: Float,
    val contrast: Float
)

/**
 * Thread-safe Kotlin wrapper around the C++17 native Live Stacking & Calibration engine.
 * Uses a read-write lock around nativeHandle so concurrent worker/GL threads never use-after-free on close().
 */
class AstroIspBridge : Closeable {

    private val nativeHandle = AtomicLong(nativeCreate())
    private val handleLock = ReentrantReadWriteLock()
    @Volatile
    private var glTextureAllocated = false

    val isClosed: Boolean
        get() = nativeHandle.get() == 0L

    fun resetGlTextureState() {
        glTextureAllocated = false
    }

    private inline fun <T> withNativeHandle(default: T, block: (Long) -> T): T {
        return handleLock.read {
            val h = nativeHandle.get()
            if (h == 0L) default else block(h)
        }
    }

    fun configure(config: StackConfig) {
        withNativeHandle(Unit) { h ->
            nativeConfigure(
                h,
                config.starSigmaThreshold,
                config.maxStarsForAlign,
                config.minStarsRequired,
                config.maxAllowedFwhm,
                config.matchTolerancePx
            )
        }
    }

    fun resetStack() {
        withNativeHandle(Unit) { h ->
            nativeReset(h)
            glTextureAllocated = false
        }
    }

    fun addDarkFrameYuyv(yuyvDirectBuffer: ByteBuffer, width: Int, height: Int): Int {
        require(yuyvDirectBuffer.isDirect) { "yuyvDirectBuffer must be a direct ByteBuffer" }
        return withNativeHandle(0) { h ->
            nativeAddDarkFrameYuyv(h, yuyvDirectBuffer, width, height)
        }
    }

    fun finalizeMasterDark(): Boolean {
        return withNativeHandle(false) { h ->
            nativeFinalizeMasterDark(h)
        }
    }

    fun addFlatFrameYuyv(yuyvDirectBuffer: ByteBuffer, width: Int, height: Int): Int {
        require(yuyvDirectBuffer.isDirect) { "yuyvDirectBuffer must be a direct ByteBuffer" }
        return withNativeHandle(0) { h ->
            nativeAddFlatFrameYuyv(h, yuyvDirectBuffer, width, height)
        }
    }

    fun finalizeMasterFlat(): Boolean {
        return withNativeHandle(false) { h ->
            nativeFinalizeMasterFlat(h)
        }
    }

    fun clearCalibration() {
        withNativeHandle(Unit) { h ->
            nativeClearCalibration(h)
        }
    }

    fun clearCalibrationStaging(clearDark: Boolean = false, clearFlat: Boolean = false) {
        withNativeHandle(Unit) { h ->
            nativeClearCalibrationStaging(h, clearDark, clearFlat)
        }
    }

    fun processFrameYuyv(
        yuyvDirectBuffer: ByteBuffer,
        width: Int,
        height: Int
    ): Pair<Boolean, StackStats> {
        require(yuyvDirectBuffer.isDirect) { "yuyvDirectBuffer must be a direct ByteBuffer" }
        val statsScratch = FloatArray(8)
        return withNativeHandle(false to StackStats()) { h ->
            val accepted = nativeProcessFrameYuyv(h, yuyvDirectBuffer, width, height, statsScratch)
            val stats = StackStats(
                framesAccepted = statsScratch[0].toInt(),
                framesRejected = statsScratch[1].toInt(),
                lastStarsFound = statsScratch[2].toInt(),
                inliers = statsScratch[3].toInt(),
                lastFwhm = statsScratch[4],
                dx = statsScratch[5],
                dy = statsScratch[6],
                thetaDeg = statsScratch[7]
            )
            accepted to stats
        }
    }

    fun computeAutoStretch(
        targetBackground: Float = 0.20f,
        shadowSigma: Float = 2.8f
    ): MtfStretchParams? {
        val mtfScratch = FloatArray(3)
        return withNativeHandle(null) { h ->
            if (!nativeComputeAutoStretch(h, targetBackground, shadowSigma, mtfScratch)) {
                null
            } else {
                MtfStretchParams(
                    blackPoint = mtfScratch[0],
                    midtones = mtfScratch[1],
                    whitePoint = mtfScratch[2]
                )
            }
        }
    }

    fun uploadStackToGlTexture(textureId: Int): Boolean {
        return withNativeHandle(false) { h ->
            val ok = nativeUploadStackToGlTexture(h, textureId, !glTextureAllocated)
            if (ok) glTextureAllocated = true
            ok
        }
    }

    fun uploadLiveYuyvToGlTexture(
        textureId: Int,
        yuyvDirectBuffer: ByteBuffer,
        width: Int,
        height: Int,
        allocateStorage: Boolean
    ) {
        yuyvDirectBuffer.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        val packedWidth = width / 2
        if (allocateStorage) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                packedWidth, height, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, yuyvDirectBuffer
            )
        } else {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0,
                packedWidth, height,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, yuyvDirectBuffer
            )
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    fun addDarkFrameNv21(nv21: ByteArray, width: Int, height: Int): Int {
        return withNativeHandle(0) { h ->
            nativeAddDarkFrameNv21(h, nv21, width, height)
        }
    }

    fun addFlatFrameNv21(nv21: ByteArray, width: Int, height: Int): Int {
        return withNativeHandle(0) { h ->
            nativeAddFlatFrameNv21(h, nv21, width, height)
        }
    }

    fun processFrameNv21(nv21: ByteArray, width: Int, height: Int): Pair<Boolean, StackStats> {
        val statsScratch = FloatArray(8)
        return withNativeHandle(false to StackStats()) { h ->
            val accepted = nativeProcessFrameNv21(h, nv21, width, height, statsScratch)
            val stats = StackStats(
                framesAccepted = statsScratch[0].toInt(),
                framesRejected = statsScratch[1].toInt(),
                lastStarsFound = statsScratch[2].toInt(),
                inliers = statsScratch[3].toInt(),
                lastFwhm = statsScratch[4],
                dx = statsScratch[5],
                dy = statsScratch[6],
                thetaDeg = statsScratch[7]
            )
            accepted to stats
        }
    }

    fun uploadLiveNv21ToGlTextures(
        yTexId: Int,
        uvTexId: Int,
        yBuffer: ByteBuffer,
        uvBuffer: ByteBuffer,
        width: Int,
        height: Int,
        allocateStorage: Boolean
    ) {
        yBuffer.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, yTexId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (allocateStorage) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, width, height, 0, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, yBuffer)
        } else {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width, height, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, yBuffer)
        }

        uvBuffer.rewind()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, uvTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        if (allocateStorage) {
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, width / 2, height / 2, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, uvBuffer)
        } else {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, width / 2, height / 2, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, uvBuffer)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    fun computeHistogramNv21(nv21: ByteArray, width: Int, height: Int): FloatArray? {
        val out = FloatArray(256)
        return if (nativeComputeHistogramNv21(nv21, width, height, out)) out else null
    }

    fun computeHistogramStack(): FloatArray? {
        val out = FloatArray(256)
        return withNativeHandle(null) { h ->
            if (nativeComputeHistogramStack(h, out)) out else null
        }
    }

    fun analyzeFocusRoiNv21(
        nv21: ByteArray,
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int,
        roiSize: Int,
        nightVision: Boolean
    ): FocusRoiResult? {
        if (roiSize < 8) return null
        val argb = IntArray(roiSize * roiSize)
        val metrics = FloatArray(4)
        if (!nativeAnalyzeFocusRoiNv21(nv21, width, height, centerX, centerY, roiSize, nightVision, argb, metrics)) {
            return null
        }
        val bmp = Bitmap.createBitmap(argb, roiSize, roiSize, Bitmap.Config.ARGB_8888)
        return FocusRoiResult(
            bitmap = bmp,
            fwhmPx = metrics[0],
            edgeSharpness = metrics[1],
            peakLuma = metrics[2],
            contrast = metrics[3]
        )
    }

    fun analyzeFocusRoiStack(
        centerX: Int,
        centerY: Int,
        roiSize: Int,
        nightVision: Boolean
    ): FocusRoiResult? {
        if (roiSize < 8) return null
        val argb = IntArray(roiSize * roiSize)
        val metrics = FloatArray(4)
        return withNativeHandle(null) { h ->
            if (!nativeAnalyzeFocusRoiStack(h, centerX, centerY, roiSize, nightVision, argb, metrics)) {
                null
            } else {
                val bmp = Bitmap.createBitmap(argb, roiSize, roiSize, Bitmap.Config.ARGB_8888)
                FocusRoiResult(
                    bitmap = bmp,
                    fwhmPx = metrics[0],
                    edgeSharpness = metrics[1],
                    peakLuma = metrics[2],
                    contrast = metrics[3]
                )
            }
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
    private external fun nativeReset(handle: Long)
    private external fun nativeConfigure(
        handle: Long,
        starSigmaThreshold: Float,
        maxStars: Int,
        minStars: Int,
        maxAllowedFwhm: Float,
        matchTolerancePx: Float
    )
    private external fun nativeAddDarkFrameYuyv(handle: Long, yuyvBuffer: ByteBuffer, width: Int, height: Int): Int
    private external fun nativeFinalizeMasterDark(handle: Long): Boolean
    private external fun nativeAddFlatFrameYuyv(handle: Long, yuyvBuffer: ByteBuffer, width: Int, height: Int): Int
    private external fun nativeFinalizeMasterFlat(handle: Long): Boolean
    private external fun nativeClearCalibration(handle: Long)
    private external fun nativeClearCalibrationStaging(handle: Long, clearDark: Boolean, clearFlat: Boolean)
    private external fun nativeProcessFrameYuyv(
        handle: Long, yuyvBuffer: ByteBuffer, width: Int, height: Int, outStats: FloatArray
    ): Boolean
    private external fun nativeComputeAutoStretch(
        handle: Long, targetBg: Float, shadowSigma: Float, outMtf: FloatArray
    ): Boolean
    private external fun nativeUploadStackToGlTexture(
        handle: Long, textureId: Int, allocateStorage: Boolean
    ): Boolean
    private external fun nativeAddDarkFrameNv21(handle: Long, nv21: ByteArray, width: Int, height: Int): Int
    private external fun nativeAddFlatFrameNv21(handle: Long, nv21: ByteArray, width: Int, height: Int): Int
    private external fun nativeProcessFrameNv21(handle: Long, nv21: ByteArray, width: Int, height: Int, outStats: FloatArray): Boolean
    private external fun nativeComputeHistogramNv21(nv21: ByteArray, width: Int, height: Int, outBins: FloatArray): Boolean
    private external fun nativeComputeHistogramStack(handle: Long, outBins: FloatArray): Boolean
    private external fun nativeAnalyzeFocusRoiNv21(
        nv21: ByteArray, width: Int, height: Int,
        centerX: Int, centerY: Int, roiSize: Int, nightVision: Boolean,
        outArgb: IntArray, outMetrics: FloatArray
    ): Boolean
    private external fun nativeAnalyzeFocusRoiStack(
        handle: Long, centerX: Int, centerY: Int, roiSize: Int, nightVision: Boolean,
        outArgb: IntArray, outMetrics: FloatArray
    ): Boolean

    companion object {
        init {
            System.loadLibrary("astro_isp")
        }
    }
}
