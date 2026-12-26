package com.astro.eyepiece.renderer

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import androidx.core.graphics.createBitmap
import com.astro.eyepiece.isp.AstroIspBridge
import com.astro.eyepiece.isp.MtfStretchParams
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

data class RenderDisplayState(
    val inputMode: Int = 2, // 0 = Live YUYV, 1 = Live Stacked RGBA16F, 2 = Live NV21
    val zoomScale: Float = 1.0f,
    val panX: Float = 0.0f,
    val panY: Float = 0.0f,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val rotationSteps: Int = 0, // 0..3 => 0/90/180/270 deg
    val stretchEnabled: Boolean = true,
    val mtf: MtfStretchParams = MtfStretchParams(),
    val whiteBalanceR: Float = 1.0f,
    val whiteBalanceG: Float = 1.0f,
    val whiteBalanceB: Float = 1.0f,
    val nightVisionMode: Boolean = false,
    val showReticle: Boolean = false
)

class AstroGlRenderer(
    private val fragmentShaderSource: String,
    private val ispBridge: AstroIspBridge
) : GLSurfaceView.Renderer {

    @Volatile
    var displayState: RenderDisplayState = RenderDisplayState()

    private val frameLock = Any()
    private var pendingY: ByteBuffer? = null
    private var pendingUv: ByteBuffer? = null
    @Volatile
    private var frameWidth = 1280
    @Volatile
    private var frameHeight = 720
    @Volatile
    private var viewportWidth = 1
    @Volatile
    private var viewportHeight = 1
    private var nv21Allocated = false
    @Volatile
    private var stackUploaded = false
    private val hasNewNv21 = AtomicBoolean(false)
    private val hasNewStack = AtomicBoolean(false)
    private val pendingSnapshotCallback = AtomicReference<((Bitmap?) -> Unit)?>(null)

    private var programId = 0
    private var yTexId = 0
    private var uvTexId = 0
    private var stackTexId = 0

    private var uTextureLoc = -1
    private var uUvTextureLoc = -1
    private var uInputModeLoc = -1
    private var uImageSizeLoc = -1
    private var uViewportSizeLoc = -1
    private var uAspectScaleLoc = -1
    private var uZoomLoc = -1
    private var uPanLoc = -1
    private var uFlipLoc = -1
    private var uRotationStepsLoc = -1
    private var uWhiteBalanceLoc = -1
    private var uBlackPointLoc = -1
    private var uMidtonesLoc = -1
    private var uWhitePointLoc = -1
    private var uStretchEnabledLoc = -1
    private var uNightVisionLoc = -1
    private var uShowReticleLoc = -1
    private var uReticleCenterLoc = -1

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                     1f, -1f, 1f, 1f,
                    -1f,  1f, 0f, 0f,
                     1f,  1f, 1f, 0f
                )
            )
            position(0)
        }

    fun getAspectScale(state: RenderDisplayState = displayState): Pair<Float, Float> {
        val viewAspect = viewportWidth.toFloat() / viewportHeight.coerceAtLeast(1).toFloat()
        val rotOdd = (state.rotationSteps and 1) == 1
        val imgW = if (rotOdd) frameHeight.toFloat() else frameWidth.toFloat()
        val imgH = if (rotOdd) frameWidth.toFloat() else frameHeight.toFloat()
        val imgAspect = imgW / imgH.coerceAtLeast(1f)
        val scaleX = if (viewAspect > imgAspect) viewAspect / imgAspect else 1f
        val scaleY = if (viewAspect < imgAspect) imgAspect / viewAspect else 1f
        return scaleX to scaleY
    }

    fun submitLiveNv21Frame(nv21: ByteArray, width: Int, height: Int) {
        val ySize = width * height
        val uvSize = ySize / 2
        if (nv21.size < ySize + uvSize) return

        synchronized(frameLock) {
            if (pendingY == null || pendingY!!.capacity() < ySize ||
                width != frameWidth || height != frameHeight
            ) {
                pendingY = ByteBuffer.allocateDirect(ySize)
                pendingUv = ByteBuffer.allocateDirect(uvSize)
                frameWidth = width
                frameHeight = height
                nv21Allocated = false
            }
            pendingY!!.apply { clear(); put(nv21, 0, ySize); flip() }
            pendingUv!!.apply { clear(); put(nv21, ySize, uvSize); flip() }
        }
        hasNewNv21.set(true)
    }

    fun clearLiveFrame() {
        synchronized(frameLock) {
            nv21Allocated = false
        }
        hasNewNv21.set(false)
    }

    fun clearStackFrame() {
        stackUploaded = false
        hasNewStack.set(false)
    }

    fun notifyStackUpdated() {
        hasNewStack.set(true)
    }

    fun requestSnapshot(onCaptured: (Bitmap?) -> Unit) {
        pendingSnapshotCallback.set(onCaptured)
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        programId = buildProgram(VERTEX_SHADER_SRC, fragmentShaderSource)
        cacheUniformLocations()

        // EGL context recreation invalidates all previous GL texture storage
        synchronized(frameLock) {
            nv21Allocated = false
            if (pendingY != null && pendingUv != null) {
                hasNewNv21.set(true)
            }
        }
        stackUploaded = false
        ispBridge.resetGlTextureState()
        if (displayState.inputMode == 1) {
            hasNewStack.set(true)
        }

        val texIds = IntArray(3)
        GLES30.glGenTextures(3, texIds, 0)
        yTexId = texIds[0]
        uvTexId = texIds[1]
        stackTexId = texIds[2]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, stackTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width.coerceAtLeast(1)
        viewportHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        val state = displayState

        if (hasNewNv21.compareAndSet(true, false)) {
            synchronized(frameLock) {
                val yBuf = pendingY
                val uvBuf = pendingUv
                if (yBuf != null && uvBuf != null && !ispBridge.isClosed) {
                    ispBridge.uploadLiveNv21ToGlTextures(
                        yTexId, uvTexId, yBuf, uvBuf, frameWidth, frameHeight, !nv21Allocated
                    )
                    nv21Allocated = true
                }
            }
        }
        if (state.inputMode == 1 && hasNewStack.compareAndSet(true, false)) {
            if (!ispBridge.isClosed && ispBridge.uploadStackToGlTexture(stackTexId)) {
                stackUploaded = true
            }
        }

        // If Live Stacking is enabled but the first aligned frame hasn't arrived yet,
        // fall back to live NV21 preview instead of sampling an empty/stale stack texture.
        val effectiveInputMode = if (state.inputMode == 1 && !stackUploaded) 2 else state.inputMode

        // Do not sample unallocated YUV textures (Y=0, U=0, V=0 renders solid green)
        if (effectiveInputMode == 2 && !nv21Allocated) {
            pendingSnapshotCallback.getAndSet(null)?.invoke(null)
            return
        }

        GLES30.glUseProgram(programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (effectiveInputMode == 1) stackTexId else yTexId)
        GLES30.glUniform1i(uTextureLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, uvTexId)
        GLES30.glUniform1i(uUvTextureLoc, 1)

        GLES30.glUniform1i(uInputModeLoc, effectiveInputMode)
        GLES30.glUniform2f(uImageSizeLoc, frameWidth.toFloat(), frameHeight.toFloat())
        GLES30.glUniform2f(uViewportSizeLoc, viewportWidth.toFloat(), viewportHeight.toFloat())
        val (scaleX, scaleY) = getAspectScale(state)
        GLES30.glUniform2f(uAspectScaleLoc, scaleX, scaleY)
        GLES30.glUniform1f(uZoomLoc, state.zoomScale)
        GLES30.glUniform2f(uPanLoc, state.panX, state.panY)
        GLES30.glUniform2f(uFlipLoc, if (state.flipH) -1f else 1f, if (state.flipV) -1f else 1f)
        GLES30.glUniform1i(uRotationStepsLoc, state.rotationSteps and 3)
        GLES30.glUniform3f(uWhiteBalanceLoc, state.whiteBalanceR, state.whiteBalanceG, state.whiteBalanceB)
        GLES30.glUniform1f(uBlackPointLoc, state.mtf.blackPoint)
        GLES30.glUniform1f(uMidtonesLoc, state.mtf.midtones)
        GLES30.glUniform1f(uWhitePointLoc, state.mtf.whitePoint)
        GLES30.glUniform1i(uStretchEnabledLoc, if (state.stretchEnabled) 1 else 0)
        GLES30.glUniform1i(uNightVisionLoc, if (state.nightVisionMode) 1 else 0)
        GLES30.glUniform1i(uShowReticleLoc, if (state.showReticle) 1 else 0)
        GLES30.glUniform2f(uReticleCenterLoc, 0.5f, 0.5f)

        quadVertices.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        quadVertices.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVertices)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)

        val callback = pendingSnapshotCallback.getAndSet(null)
        if (callback != null) {
            val bmp = if (viewportWidth > 0 && viewportHeight > 0) {
                readFramebufferToBitmap(viewportWidth, viewportHeight)
            } else null
            callback(bmp)
        }
    }

    private fun readFramebufferToBitmap(w: Int, h: Int): Bitmap {
        val raw = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, raw)
        val rowBytes = w * 4
        val topRow = ByteArray(rowBytes)
        val bottomRow = ByteArray(rowBytes)
        val halfH = h / 2
        for (y in 0 until halfH) {
            val topOffset = y * rowBytes
            val botOffset = (h - 1 - y) * rowBytes
            raw.position(topOffset)
            raw.get(topRow)
            raw.position(botOffset)
            raw.get(bottomRow)
            raw.position(topOffset)
            raw.put(bottomRow)
            raw.position(botOffset)
            raw.put(topRow)
        }
        raw.rewind()
        return createBitmap(w, h).apply {
            copyPixelsFromBuffer(raw)
        }
    }

    private fun cacheUniformLocations() {
        uTextureLoc        = GLES30.glGetUniformLocation(programId, "uTexture")
        uUvTextureLoc      = GLES30.glGetUniformLocation(programId, "uUvTexture")
        uInputModeLoc      = GLES30.glGetUniformLocation(programId, "uInputMode")
        uImageSizeLoc      = GLES30.glGetUniformLocation(programId, "uImageSize")
        uViewportSizeLoc   = GLES30.glGetUniformLocation(programId, "uViewportSize")
        uAspectScaleLoc    = GLES30.glGetUniformLocation(programId, "uAspectScale")
        uZoomLoc           = GLES30.glGetUniformLocation(programId, "uZoom")
        uPanLoc            = GLES30.glGetUniformLocation(programId, "uPan")
        uFlipLoc           = GLES30.glGetUniformLocation(programId, "uFlip")
        uRotationStepsLoc  = GLES30.glGetUniformLocation(programId, "uRotationSteps")
        uWhiteBalanceLoc   = GLES30.glGetUniformLocation(programId, "uWhiteBalance")
        uBlackPointLoc     = GLES30.glGetUniformLocation(programId, "uBlackPoint")
        uMidtonesLoc       = GLES30.glGetUniformLocation(programId, "uMidtones")
        uWhitePointLoc     = GLES30.glGetUniformLocation(programId, "uWhitePoint")
        uStretchEnabledLoc = GLES30.glGetUniformLocation(programId, "uStretchEnabled")
        uNightVisionLoc    = GLES30.glGetUniformLocation(programId, "uNightVisionMode")
        uShowReticleLoc    = GLES30.glGetUniformLocation(programId, "uShowReticle")
        uReticleCenterLoc  = GLES30.glGetUniformLocation(programId, "uReticleCenter")
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("GLSL compile error: $log")
        }
        return shader
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            error("GLSL link error: $log")
        }
        return prog
    }

    companion object {
        private const val VERTEX_SHADER_SRC = """#version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                vTexCoord = aTexCoord;
                gl_Position = vec4(aPosition, 0.0, 1.0);
            }
        """
    }
}
