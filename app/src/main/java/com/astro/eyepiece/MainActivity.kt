package com.astro.eyepiece

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.astro.eyepiece.camera.UvcEyepieceController
import com.astro.eyepiece.debug.AstroDebugLogger
import com.astro.eyepiece.isp.AstroIspBridge
import com.astro.eyepiece.recorder.SerRecorderBridge
import com.astro.eyepiece.renderer.AstroGlRenderer
import com.astro.eyepiece.ui.EyepieceViewerScreen
import com.astro.eyepiece.voice.VoiceShutterController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private lateinit var ispBridge: AstroIspBridge
    private lateinit var serBridge: SerRecorderBridge
    private lateinit var renderer: AstroGlRenderer
    private lateinit var controller: UvcEyepieceController
    private lateinit var voiceShutter: VoiceShutterController
    private var glSurfaceView: GLSurfaceView? = null
    private val statusBanner = MutableStateFlow<String?>(null)
    private val shutterFlashTick = MutableStateFlow(0)

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) controller.startDiscovery() else showBanner("需要相机权限才能访问 UVC 电子目镜")
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voiceShutter.start() else showBanner("需要麦克风权限才能启用语音拍照")
    }

    private val createSerDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
            if (pfd != null) controller.startSerRecording(pfd)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AstroDebugLogger.i("App", "MainActivity onCreate started")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveFullscreen()

        val shaderSrc = assets.open("shaders/yuyv_mtf_stretch.frag").bufferedReader().use { it.readText() }
        ispBridge = AstroIspBridge()
        serBridge = SerRecorderBridge()
        renderer = AstroGlRenderer(shaderSrc, ispBridge)
        controller = UvcEyepieceController(
            context = applicationContext,
            ispBridge = ispBridge,
            serBridge = serBridge,
            renderer = renderer,
            onRequestRender = { glSurfaceView?.requestRender() },
            onStatusMessage = ::showBanner
        )
        voiceShutter = VoiceShutterController(
            context = this,
            onTriggerPhoto = { captureAndSavePng(fromVoice = true) },
            onTriggerStartRecord = {
                if (!controller.uiState.value.isRecordingMp4) {
                    controller.startMp4Recording()
                }
            },
            onTriggerStopRecord = {
                if (controller.uiState.value.isRecordingMp4) {
                    controller.stopMp4Recording(autoStopped = false)
                }
                if (controller.uiState.value.isRecordingSer) {
                    controller.stopSerRecording(autoStopped = false)
                }
            },
            onStatusMessage = ::showBanner
        )

        setContent {
            val uiState by controller.uiState.collectAsState()
            val banner by statusBanner.collectAsState()
            val voiceEnabled by voiceShutter.isEnabled.collectAsState()
            val flashTick by shutterFlashTick.collectAsState()
            val debugLogs by AstroDebugLogger.lines.collectAsState()
            EyepieceViewerScreen(
                state = uiState,
                histogramBinsFlow = controller.histogramBins,
                focusAssistFlow = controller.focusAssist,
                statusBanner = banner,
                voiceShutterEnabled = voiceEnabled,
                shutterFlashTick = flashTick,
                debugLogs = debugLogs,
                onCopyDebugLogs = {
                    val ok = AstroDebugLogger.copyToClipboard(this)
                    showBanner(if (ok) "已复制全部调试日志到剪贴板" else "复制日志失败")
                },
                onClearDebugLogs = {
                    AstroDebugLogger.clear()
                    showBanner("已清空调试日志")
                },
                renderer = renderer,
                onBindGlSurface = { glSurfaceView = it },
                onTakePhoto = { captureAndSavePng(fromVoice = false) },
                onToggleUsbConnection = controller::toggleUsbConnection,
                onReconnectUsb = controller::reconnectUsbDevice,
                onToggleVoiceShutter = ::toggleVoiceShutter,
                onTapFocusPoint = controller::onTapFocusPoint,
                onToggleFocusAssist = controller::toggleFocusAssist,
                onToggleFocusZoom = controller::toggleFocusZoom,
                onCycleFocusMetricMode = controller::cycleFocusMetricMode,
                onResetFocusPeak = controller::resetFocusPeak,
                onCloseFocusAssist = controller::closeFocusAssist,
                onToggleMp4Record = controller::toggleMp4Recording,
                onSetRecordingLimitMode = controller::setRecordingLimitMode,
                onSetFrameLimit = controller::setFrameLimit,
                onSetDurationSecLimit = controller::setDurationSecLimit,
                onApplyScenePreset = controller::applyScenePreset,
                onSaveCurrentPreset = controller::saveCurrentToActivePreset,
                onResetActivePreset = controller::resetActivePresetToDefault,
                onTransformGesture = controller::applyTransformGesture,
                onResetZoomPan = controller::resetZoomPan,
                onSelectResolution = controller::selectResolution,
                onSelectFormatYuyv = controller::selectPreviewFormat,
                onToggleFlipH = controller::toggleFlipH,
                onToggleFlipV = controller::toggleFlipV,
                onRotate90 = controller::rotate90,
                onResetOrientation = controller::resetOrientation,
                onToggleHistogram = controller::toggleHistogram,
                onSetExposure = controller::setExposure,
                onSetShutterTimeMs = controller::setShutterTimeMs,
                onSetGain = controller::setGain,
                onSetGamma = controller::setGamma,
                onSetBrightness = controller::setBrightness,
                onSetContrast = controller::setContrast,
                onSetSharpness = controller::setSharpness,
                onSetAutoWb = controller::setAutoWhiteBalance,
                onResetHardware = controller::resetHardwareEnhancements,
                onToggleLiveStack = controller::toggleLiveStacking,
                onAutoStretch = controller::triggerAutoStretch,
                onUpdateMtf = controller::updateMtf,
                onSetStretchEnabled = controller::setStretchEnabled,
                onResetMtfStretch = controller::resetMtfStretch,
                onCaptureDark = { controller.startDarkCapture(10) },
                onCaptureFlat = { controller.startFlatCapture(10) },
                onClearCalibration = controller::clearCalibration,
                onToggleSerRecord = {
                    if (uiState.isRecordingSer) {
                        controller.stopSerRecording(autoStopped = false)
                    } else {
                        launchSerDocumentPicker()
                    }
                },
                onToggleNightVision = controller::toggleNightVision,
                onToggleReticle = controller::toggleReticle
            )
        }

        ensureCameraPermissionAndDiscover()
    }

    private fun launchSerDocumentPicker() {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        createSerDocumentLauncher.launch("astro_$stamp.ser")
    }

    private fun toggleVoiceShutter() {
        if (voiceShutter.isEnabled.value) {
            voiceShutter.stop()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            voiceShutter.start()
        } else {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun captureAndSavePng(fromVoice: Boolean = false) {
        if (!controller.uiState.value.cameraStreaming && !controller.uiState.value.liveStacking) {
            showBanner("暂无有效画面，无法拍照")
            return
        }
        shutterFlashTick.value += 1
        renderer.requestSnapshot { bitmap ->
            if (bitmap == null) {
                showBanner("暂无有效画面，无法拍照")
                return@requestSnapshot
            }
            lifecycleScope.launch(Dispatchers.IO) {
                val savedName = saveBitmapToGalleryPng(bitmap)
                bitmap.recycle()
                val prefix = if (fromVoice) "语音拍照已保存" else "已保存照片"
                showBanner(if (savedName != null) "$prefix: $savedName" else "拍照保存失败")
            }
        }
        glSurfaceView?.requestRender()
    }

    private fun saveBitmapToGalleryPng(bitmap: Bitmap): String? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Astro_$stamp.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AstroEyepiece")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            }
            fileName
        } catch (_: Exception) {
            contentResolver.delete(uri, null, null)
            null
        }
    }

    private fun showBanner(message: String) {
        lifecycleScope.launch {
            statusBanner.value = message
            delay(2800)
            if (statusBanner.value == message) statusBanner.value = null
        }
    }

    private fun ensureCameraPermissionAndDiscover() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            controller.startDiscovery()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onPause() {
        glSurfaceView?.onPause()
        voiceShutter.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        glSurfaceView?.onResume()
        voiceShutter.resume()
    }

    override fun onDestroy() {
        glSurfaceView?.onPause()
        voiceShutter.release()
        controller.close()
        serBridge.close()
        ispBridge.close()
        super.onDestroy()
    }
}
