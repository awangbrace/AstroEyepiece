package com.astro.eyepiece.camera

import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

import android.content.Context
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import com.astro.eyepiece.debug.AstroDebugLogger
import com.astro.eyepiece.isp.AstroIspBridge
import com.astro.eyepiece.isp.FocusRoiResult
import com.astro.eyepiece.isp.MtfStretchParams
import com.astro.eyepiece.isp.StackStats
import com.astro.eyepiece.recorder.Mp4RecordingStats
import com.astro.eyepiece.recorder.Mp4VideoRecorder
import com.astro.eyepiece.recorder.SerRecorderBridge
import com.astro.eyepiece.recorder.SerRecordingConfig
import com.astro.eyepiece.recorder.SerRecordingStats
import com.astro.eyepiece.renderer.AstroGlRenderer
import com.astro.eyepiece.renderer.RenderDisplayState
import com.jiangdg.ausbc.MultiCameraClient
import com.jiangdg.ausbc.callback.ICameraStateCallBack
import com.jiangdg.ausbc.callback.IDeviceConnectCallBack
import com.jiangdg.ausbc.callback.IPreviewDataCallBack
import com.jiangdg.ausbc.camera.CameraUVC
import com.jiangdg.ausbc.camera.bean.CameraRequest
import com.jiangdg.usb.USBMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class CalibrationCaptureMode { NONE, DARK, FLAT }

enum class FocusMetricMode { AUTO_BOTH, STAR_FWHM, LUNAR_EDGE }

data class FocusAssistState(
    val active: Boolean = false,
    val centerNormX: Float = 0.5f,
    val centerNormY: Float = 0.5f,
    val sensorX: Int = 640,
    val sensorY: Int = 360,
    val zoomFactor: Int = 4,
    val metricMode: FocusMetricMode = FocusMetricMode.AUTO_BOTH,
    val fwhmPx: Float = 0f,
    val bestFwhmPx: Float = 0f,
    val edgeSharpness: Float = 0f,
    val bestEdgeSharpness: Float = 0f,
    val peakLuma: Float = 0f,
    val fwhmHistory: List<Float> = emptyList(),
    val sharpnessHistory: List<Float> = emptyList(),
    val cropBitmap: Bitmap? = null,
    val cropVersion: Long = 0L
)

data class EyepieceUiState(
    val deviceConnected: Boolean = false,
    val cameraStreaming: Boolean = false,
    val deviceName: String = "等待接入 UVC 电子目镜",
    val frameWidth: Int = 640,
    val frameHeight: Int = 480,
    val availableSizes: List<Pair<Int, Int>> = listOf(640 to 480, 800 to 600, 1280 to 720, 1280 to 1024, 1920 to 1080),
    val useYuyvFormat: Boolean = true,
    val liveFps: Float = 0f,
    // Persistent Scene Presets (Planetary / Lunar / DSO)
    val activeScene: AstroScenePreset = AstroScenePreset.NORMAL,
    // Hardware UVC exposure & enhancement
    val autoExposure: Boolean = true,
    val exposurePercent: Float = 50f,
    val exposureMs: Float = 10f,
    val exposureMinMs: Float = 0.1f,
    val exposureMaxMs: Float = 1000f,
    val exposureRangeKnown: Boolean = false,
    val gainPercent: Float = 20f,
    val gammaPercent: Float = 50f,
    val brightnessPercent: Float = 50f,
    val contrastPercent: Float = 50f,
    val sharpnessPercent: Float = 50f,
    val autoWhiteBalance: Boolean = true,
    // Live 256-bin histogram overlay
    val showHistogram: Boolean = true,
    val histogramBins: FloatArray = FloatArray(256),
    // Tap-to-focus 4x/8x PiP magnifier + real-time FWHM & lunar edge sharpness curve
    val focusAssist: FocusAssistState = FocusAssistState(),
    // Live Stacking & Calibration
    val liveStacking: Boolean = false,
    val stackStats: StackStats = StackStats(),
    val calibrationMode: CalibrationCaptureMode = CalibrationCaptureMode.NONE,
    val calibrationProgress: Int = 0,
    val calibrationTarget: Int = 10,
    val hasMasterDark: Boolean = false,
    val hasMasterFlat: Boolean = false,
    // Recording (MP4 MediaCodec + SER v3 lossless) & auto-stop limits
    val recordingLimitMode: RecordingLimitMode = RecordingLimitMode.UNLIMITED,
    val frameLimit: Int = 1000,
    val durationSecLimit: Int = 60,
    val isRecordingMp4: Boolean = false,
    val mp4Stats: Mp4RecordingStats = Mp4RecordingStats(),
    val isRecordingSer: Boolean = false,
    val serStats: SerRecordingStats = SerRecordingStats(),
    val serElapsedSec: Float = 0f,
    // GPU display state
    val display: RenderDisplayState = RenderDisplayState()
)

class UvcEyepieceController(
    private val context: Context,
    private val ispBridge: AstroIspBridge,
    private val serBridge: SerRecorderBridge,
    private val renderer: AstroGlRenderer,
    private val onRequestRender: () -> Unit,
    private val onStatusMessage: (String) -> Unit
) : Closeable {

    private val presetStore = AstroPresetStore(context)
    private val mp4Recorder = Mp4VideoRecorder(context)

    private val ispExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AstroIspWorker").apply { priority = Thread.NORM_PRIORITY }
    }
    private val serCloseExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AstroSerCloser").apply { priority = Thread.NORM_PRIORITY }
    }
    private val ispBusy = AtomicBoolean(false)
    private val calTargetFrames = AtomicInteger(10)

    private val _uiState = MutableStateFlow(EyepieceUiState())
    val uiState: StateFlow<EyepieceUiState> = _uiState.asStateFlow()

    private var cameraClient: MultiCameraClient? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCamera: CameraUVC? = null
    private var activeDevice: UsbDevice? = null
    private var activeCtrlBlock: USBMonitor.UsbControlBlock? = null
    private var activePfd: ParcelFileDescriptor? = null
    private var autoResolutionApplied = false
    private var userDisconnected = false
    @Volatile private var closed = false
    @Volatile private var cameraOpening = false
    @Volatile private var switchingResolution = false
    private var resSwitchTimeoutRunnable: Runnable? = null
    private var pendingRetryRunnable: Runnable? = null
    private var cachedUvcMinExp = 1
    private var cachedUvcMaxExp = 5000
    private var cachedExpRangeValid = false
    private var uvcCameraField: Field? = null
    private var uvcNativePtrField: Field? = null
    private var uvcExpMinField: Field? = null
    private var uvcExpMaxField: Field? = null
    private var uvcUpdateExpLimitMethod: Method? = null
    private var uvcSetExpModeMethod: Method? = null
    private var uvcSetExpMethod: Method? = null
    private var lastPermReqTsMs = 0L
    private var lastCloseTsMs = 0L
    private var native99RetryCount = 0
    private val framesSinceOpen = AtomicInteger(0)
    private var noFrameWatchdog: Runnable? = null

    private var fpsFrameCount = 0
    private var fpsLastTsMs = System.currentTimeMillis()
    private var lastHistTsMs = 0L
    private var lastFocusTsMs = 0L
    private var lastRecStatsUiTsMs = 0L
    @Volatile private var serStartTsMs = 0L
    private val mp4AutoStopPending = AtomicBoolean(false)
    private val serAutoStopPending = AtomicBoolean(false)
    private val serStopping = AtomicBoolean(false)

    init {
        // Start clean with camera native Auto Exposure & no forced stretch (matching USB Camera defaults).
        // User can tap Planetary/Lunar/DSO presets or adjust shutter/gain manually anytime.
        val lastScene = presetStore.loadLastActiveScene()
        _uiState.update { cur ->
            val cleanDisplay = cur.display.copy(stretchEnabled = false)
            renderer.displayState = cleanDisplay
            cur.copy(
                activeScene = lastScene,
                useYuyvFormat = true,
                autoExposure = true,
                display = cleanDisplay
            )
        }
    }

    private val previewCallback = object : IPreviewDataCallBack {
        override fun onPreviewData(
            data: ByteArray?,
            width: Int,
            height: Int,
            format: IPreviewDataCallBack.DataFormat
        ) {
            if (data == null || width <= 0 || height <= 0) return
            if (format == IPreviewDataCallBack.DataFormat.NV21) {
                onNv21Frame(data, width, height)
            }
        }
    }

    private val deviceConnectCallback = object : IDeviceConnectCallBack {
        override fun onAttachDev(device: UsbDevice?) {
            device ?: return
            AstroDebugLogger.i("UVC", "onAttachDev: ${device.productName} (${String.format("%04x:%04x", device.vendorId, device.productId)}, cls=${device.deviceClass})")
            if (userDisconnected) return
            if (activeCamera != null && (cameraOpening || _uiState.value.cameraStreaming)) return
            val now = System.currentTimeMillis()
            if (now - lastPermReqTsMs < 1500L) return
            lastPermReqTsMs = now
            cameraClient?.requestPermission(device)
        }

        override fun onDetachDec(device: UsbDevice?) {
            AstroDebugLogger.w("UVC", "onDetachDec: ${device?.productName}")
            clearResolutionSwitchGuard()
            closeActiveCamera(closeCtrlBlock = true)
            activeDevice = null
        }

        override fun onConnectDev(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            if (device == null || ctrlBlock == null) return
            AstroDebugLogger.i("UVC", "onConnectDev: ${device.productName} (${String.format("%04x:%04x", device.vendorId, device.productId)}) userDisc=$userDisconnected streaming=${_uiState.value.cameraStreaming}")
            if (activeCamera != null && (cameraOpening || _uiState.value.cameraStreaming) && activeDevice?.deviceId == device.deviceId) {
                AstroDebugLogger.i("UVC", "Ignore duplicate onConnectDev (opening=$cameraOpening, streaming=${_uiState.value.cameraStreaming})")
                return
            }
            // Close any previously leaked UsbControlBlock before replacing it
            if (activeCtrlBlock != null && activeCtrlBlock !== ctrlBlock) {
                closeCtrlBlockSafely()
            }
            activeDevice = device
            activeCtrlBlock = ctrlBlock
            if (userDisconnected) {
                closeCtrlBlockSafely()
                return
            }
            val s = _uiState.value
            openUvcCamera(device, ctrlBlock, s.frameWidth, s.frameHeight, s.useYuyvFormat)
        }

        override fun onDisConnectDec(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) {
            if (switchingResolution) {
                AstroDebugLogger.i("UVC", "onDisConnectDec ignored (resolution switch in progress)")
                return
            }
            AstroDebugLogger.w("UVC", "onDisConnectDec: ${device?.productName}")
            closeActiveCamera(closeCtrlBlock = true)
        }

        override fun onCancelDev(device: UsbDevice?) {
            AstroDebugLogger.w("UVC", "onCancelDev: USB permission denied for ${device?.productName}")
            onStatusMessage("未授予 USB 电子目镜访问权限")
        }
    }

    fun startDiscovery() {
        if (cameraClient != null) return
        val client = MultiCameraClient(context, deviceConnectCallback)
        cameraClient = client
        // client.register() automatically scans attached USB devices and fires onAttachDev once
        client.register()
    }

    private fun findConnectedUvcDevice(): UsbDevice? {
        val fromClient = runCatching { cameraClient?.getDeviceList(null) }.getOrNull().orEmpty()
        if (fromClient.isNotEmpty()) return fromClient.first()
        val usbMgr = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return activeDevice
        val all = usbMgr.deviceList.values
        // Prefer USB Video Class (0x0E) or Miscellaneous/Composite (0xEF) devices, else any attached USB device
        return all.firstOrNull { dev ->
            dev.deviceClass == 14 || dev.deviceClass == 239 ||
                (0 until dev.interfaceCount).any { dev.getInterface(it).interfaceClass == 14 }
        } ?: all.firstOrNull() ?: activeDevice
    }

    private fun clearResolutionSwitchGuard() {
        switchingResolution = false
        resSwitchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        resSwitchTimeoutRunnable = null
    }

    private fun closeCtrlBlockSafely() {
        val oldCtrl = activeCtrlBlock
        activeCtrlBlock = null
        if (oldCtrl != null) {
            AstroDebugLogger.i("UVC", "Closing parent UsbControlBlock to prevent fd leak")
            runCatching { oldCtrl.close() }
        }
    }

    private fun cancelPendingRetry() {
        pendingRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRetryRunnable = null
    }

    private fun resetCameraClient() {
        cancelPendingRetry()
        val old = cameraClient
        cameraClient = null
        if (old != null) {
            runCatching { old.unRegister() }
            runCatching { old.destroy() }
        }
    }

    fun connectUsbDevice() {
        if (cameraOpening) {
            onStatusMessage("正在连接中，请稍候...")
            return
        }
        userDisconnected = false
        native99RetryCount = 0
        if (!_uiState.value.deviceConnected) {
            _uiState.update { it.copy(frameWidth = 640, frameHeight = 480, useYuyvFormat = true) }
        }
        // Ensure any leftover UsbControlBlock fd is closed before requesting a fresh connection
        closeCtrlBlockSafely()
        if (cameraClient == null) {
            val client = MultiCameraClient(context, deviceConnectCallback)
            cameraClient = client
            client.register()
        }
        val client = cameraClient ?: return
        val target = findConnectedUvcDevice()
        if (target != null) {
            lastPermReqTsMs = System.currentTimeMillis()
            AstroDebugLogger.i("UVC", "Manual connectUsbDevice -> requestPermission(${target.productName})")
            onStatusMessage("正在连接 ${target.productName ?: "USB 电子目镜"}...")
            client.requestPermission(target)
        } else {
            onStatusMessage("未检测到 USB 电子目镜，请检查 OTG 连接或重新插拔")
        }
    }

    fun disconnectUsbDevice() {
        AstroDebugLogger.i("UVC", "Manual disconnectUsbDevice")
        cancelPendingRetry()
        clearResolutionSwitchGuard()
        userDisconnected = true
        closeActiveCamera(closeCtrlBlock = true)
        renderer.clearLiveFrame()
        onRequestRender()
        onStatusMessage("已断开 USB 电子目镜")
    }

    fun toggleUsbConnection() {
        if (activeCamera != null || _uiState.value.deviceConnected) {
            disconnectUsbDevice()
        } else {
            connectUsbDevice()
        }
    }

    fun reconnectUsbDevice() {
        AstroDebugLogger.i("UVC", "Manual reconnectUsbDevice")
        cancelPendingRetry()
        clearResolutionSwitchGuard()
        userDisconnected = false
        native99RetryCount = 0
        closeActiveCamera(closeCtrlBlock = true)
        renderer.clearLiveFrame()
        onRequestRender()
        onStatusMessage("正在重新连接 USB 电子目镜...")
        val retry = Runnable {
            pendingRetryRunnable = null
            if (!closed && !userDisconnected) connectUsbDevice()
        }
        pendingRetryRunnable = retry
        mainHandler.postDelayed(retry, 600L)
    }

    private fun scheduleNoFrameWatchdog(cam: CameraUVC, width: Int, height: Int) {
        noFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
        framesSinceOpen.set(0)
        if (width <= 640 && height <= 480) return
        val watchdog = Runnable {
            if (activeCamera === cam && framesSinceOpen.get() == 0 && !switchingResolution) {
                AstroDebugLogger.w("UVC", "No-frame watchdog fired for ${width}x${height}; falling back to 640x480")
                onStatusMessage("${width}×${height} 带宽受限无画面，自动回退 640×480")
                selectResolution(640, 480)
            }
        }
        noFrameWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 5000L)
    }

    private fun openUvcCamera(
        device: UsbDevice,
        ctrlBlock: USBMonitor.UsbControlBlock,
        reqWidth: Int,
        reqHeight: Int,
        useYuyv: Boolean,
        fallbackAttempt: Int = 0
    ) {
        AstroDebugLogger.i("UVC", "openUvcCamera: ${reqWidth}x${reqHeight} ${if (useYuyv) "YUYV" else "MJPEG"} attempt=$fallbackAttempt")
        closeActiveCamera(closeCtrlBlock = false)
        cameraOpening = true
        autoResolutionApplied = false
        framesSinceOpen.set(0)
        val cam = CameraUVC(context, device)
        cam.setUsbControlBlock(ctrlBlock)
        cam.setCameraStateCallBack(object : ICameraStateCallBack {
            override fun onCameraState(
                self: MultiCameraClient.ICamera,
                code: ICameraStateCallBack.State,
                msg: String?
            ) {
                // Ignore stale callbacks from previously closed camera instances
                if (self !== activeCamera) return
                when (code) {
                    ICameraStateCallBack.State.OPENED -> {
                        clearResolutionSwitchGuard()
                        cameraOpening = false
                        native99RetryCount = 0
                        val sizes = runCatching {
                            cam.getAllPreviewSizes(null)
                                ?.map { it.width to it.height }
                                ?.distinct()
                                ?.sortedBy { it.first * it.second }
                                ?.takeLast(8)
                        }.getOrNull().orEmpty()

                        val curReqW = _uiState.value.frameWidth
                        val curReqH = _uiState.value.frameHeight

                        _uiState.update {
                            it.copy(
                                deviceConnected = true,
                                cameraStreaming = true,
                                useYuyvFormat = useYuyv,
                                availableSizes = if (sizes.isNotEmpty()) sizes else it.availableSizes,
                                deviceName = device.productName ?: "UVC 目镜 (${device.vendorId}:${device.productId})"
                            )
                        }

                        // Stream immediately at the opened resolution (default 640x480 YUYV);
                        // all native resolutions (e.g. 1280x960, 1280x1024) are listed in「画面」for 1-tap switching.

                        val fmtName = if (useYuyv) "YUYV" else "MJPEG"
                        AstroDebugLogger.i("UVC", "State.OPENED: ${curReqW}x${curReqH} $fmtName | sizes=${sizes.joinToString { "${it.first}x${it.second}" }}")
                        onStatusMessage("已开启 ${curReqW}×${curReqH} $fmtName")
                        scheduleNoFrameWatchdog(cam, curReqW, curReqH)
                        // Read-only hardware exposure range query; keep camera's native exposure/gain until user adjusts
                        runCatching { queryNativeExposureRange(cam) }
                        if (!_uiState.value.autoExposure) {
                            pushCurrentHardwareParamsToCamera(cam)
                        }
                    }
                    ICameraStateCallBack.State.CLOSED -> {
                        cameraOpening = false
                        AstroDebugLogger.w("UVC", "State.CLOSED: msg=$msg")
                        _uiState.update { it.copy(cameraStreaming = false) }
                    }
                    ICameraStateCallBack.State.ERROR -> {
                        clearResolutionSwitchGuard()
                        cameraOpening = false
                        AstroDebugLogger.e("UVC", "State.ERROR: msg=$msg (req=${reqWidth}x${reqHeight}, yuyv=$useYuyv, attempt=$fallbackAttempt)")
                        closeCtrlBlockSafely()
                        val isNative99 = msg?.contains("-99") == true
                        if (isNative99 && native99RetryCount < 1 && !userDisconnected) {
                            native99RetryCount++
                            AstroDebugLogger.w("UVC", "Detected nativeConnect=-99; resetting USBMonitor & retrying in 800ms")
                            onStatusMessage("USB 会话重置中，正在自动重连...")
                            closeActiveCamera(closeCtrlBlock = true)
                            resetCameraClient()
                            val retry = Runnable {
                                pendingRetryRunnable = null
                                if (!closed && !userDisconnected) {
                                    val freshClient = MultiCameraClient(context, deviceConnectCallback)
                                    cameraClient = freshClient
                                    lastPermReqTsMs = 0L
                                    freshClient.register()
                                }
                            }
                            pendingRetryRunnable = retry
                            mainHandler.postDelayed(retry, 800L)
                        } else if ((!useYuyv || reqWidth != 640 || reqHeight != 480) && fallbackAttempt == 0) {
                            onStatusMessage("当前格式/分辨率不受支持，正在以 640×480 YUYV 重连...")
                            _uiState.update { it.copy(frameWidth = 640, frameHeight = 480, useYuyvFormat = true) }
                            mainHandler.postDelayed({
                                cameraClient?.requestPermission(device)
                            }, 400L)
                        } else if (isNative99) {
                            onStatusMessage("UVC 硬件会话未释放(-99)，请重新插拔 USB 电子目镜")
                        } else {
                            onStatusMessage("UVC 打开失败: ${msg ?: "该分辨率/格式可能不受支持"}")
                        }
                    }
                }
            }
        })
        cam.addPreviewDataCallBack(previewCallback)

        val request = CameraRequest.Builder()
            .setPreviewWidth(reqWidth)
            .setPreviewHeight(reqHeight)
            .setRenderMode(CameraRequest.RenderMode.NORMAL)
            .setPreviewFormat(
                if (useYuyv) CameraRequest.PreviewFormat.FORMAT_YUYV
                else CameraRequest.PreviewFormat.FORMAT_MJPEG
            )
            .setRawPreviewData(true)
            .setAudioSource(CameraRequest.AudioSource.NONE)
            .create()

        activeCamera = cam
        val sinceClose = System.currentTimeMillis() - lastCloseTsMs
        if (lastCloseTsMs > 0L && sinceClose in 0L..399L) {
            val waitMs = 400L - sinceClose
            AstroDebugLogger.i("UVC", "Waiting ${waitMs}ms for previous nativeRelease before openCamera")
            mainHandler.postDelayed({
                if (activeCamera === cam && !userDisconnected) {
                    cam.openCamera(null, request)
                }
            }, waitMs)
        } else {
            cam.openCamera(null, request)
        }
    }

    private fun closeActiveCamera(closeCtrlBlock: Boolean = false) {
        cameraOpening = false
        noFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
        noFrameWatchdog = null
        if (_uiState.value.isRecordingMp4) stopMp4Recording(autoStopped = false)
        if (_uiState.value.isRecordingSer) stopSerRecording(autoStopped = false)
        if (_uiState.value.calibrationMode != CalibrationCaptureMode.NONE) {
            ispBridge.clearCalibrationStaging()
        }
        val closing = activeCamera
        activeCamera = null
        closing?.let { cam ->
            lastCloseTsMs = System.currentTimeMillis()
            cam.removePreviewDataCallBack(previewCallback)
            cam.closeCamera()
        }
        if (closeCtrlBlock) {
            closeCtrlBlockSafely()
        }
        _uiState.update {
            it.copy(
                deviceConnected = false,
                cameraStreaming = false,
                liveFps = 0f,
                calibrationMode = CalibrationCaptureMode.NONE,
                calibrationProgress = 0,
                deviceName = "等待接入 UVC 电子目镜"
            )
        }
    }

    fun selectResolution(width: Int, height: Int) {
        val s = _uiState.value
        if (s.frameWidth == width && s.frameHeight == height && s.cameraStreaming) return
        if (switchingResolution || cameraOpening) {
            onStatusMessage("正在切换分辨率，请稍候...")
            return
        }
        if (s.isRecordingMp4) stopMp4Recording(autoStopped = false)
        if (s.isRecordingSer) stopSerRecording(autoStopped = false)
        if (s.liveStacking) {
            ispBridge.resetStack()
            updateDisplay { it.copy(inputMode = 2) }
            _uiState.update { it.copy(liveStacking = false, stackStats = StackStats()) }
            onStatusMessage("切换分辨率已自动退出实时叠加")
        }
        if (s.calibrationMode != CalibrationCaptureMode.NONE) {
            ispBridge.clearCalibrationStaging()
            _uiState.update { it.copy(calibrationMode = CalibrationCaptureMode.NONE, calibrationProgress = 0) }
        }
        AstroDebugLogger.i("UVC", "selectResolution: ${width}x${height} (cur=${s.frameWidth}x${s.frameHeight}, streaming=${s.cameraStreaming})")
        autoResolutionApplied = true
        _uiState.update { it.copy(frameWidth = width, frameHeight = height) }
        val cam = activeCamera
        if (cam != null) {
            noFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
            noFrameWatchdog = null
            switchingResolution = true
            resSwitchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            val timeout = Runnable {
                if (switchingResolution) {
                    AstroDebugLogger.w("UVC", "Resolution switch timeout (8s) for ${width}x${height}")
                    switchingResolution = false
                }
            }
            resSwitchTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, 8000L)
            renderer.clearLiveFrame()
            onRequestRender()
            onStatusMessage("正在切换至 ${width}×${height}...")
            // libausbc updateResolution() internally closes & reopens after 1s; switchingResolution prevents onDisConnectDec from destroying activeCamera
            runCatching { cam.updateResolution(width, height) }
            return
        }
        val dev = activeDevice
        val ctrl = activeCtrlBlock
        if (dev != null && ctrl != null) {
            openUvcCamera(dev, ctrl, width, height, s.useYuyvFormat)
        }
    }

    fun selectPreviewFormat(useYuyv: Boolean) {
        val s = _uiState.value
        if (s.useYuyvFormat == useYuyv && s.cameraStreaming) return
        if (switchingResolution || cameraOpening) {
            onStatusMessage("正在切换格式，请稍候...")
            return
        }
        if (s.isRecordingMp4) stopMp4Recording(autoStopped = false)
        if (s.isRecordingSer) stopSerRecording(autoStopped = false)
        if (s.liveStacking) {
            ispBridge.resetStack()
            updateDisplay { it.copy(inputMode = 2) }
            _uiState.update { it.copy(liveStacking = false, stackStats = StackStats()) }
            onStatusMessage("切换格式已自动退出实时叠加")
        }
        if (s.calibrationMode != CalibrationCaptureMode.NONE) {
            ispBridge.clearCalibrationStaging()
            _uiState.update { it.copy(calibrationMode = CalibrationCaptureMode.NONE, calibrationProgress = 0) }
        }
        _uiState.update { it.copy(useYuyvFormat = useYuyv) }
        val dev = activeDevice
        val ctrl = activeCtrlBlock
        if (dev != null && ctrl != null) {
            noFrameWatchdog?.let { mainHandler.removeCallbacks(it) }
            noFrameWatchdog = null
            switchingResolution = true
            resSwitchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            val timeout = Runnable {
                if (switchingResolution) {
                    AstroDebugLogger.w("UVC", "Format switch timeout (8s) for yuyv=$useYuyv")
                    switchingResolution = false
                }
            }
            resSwitchTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, 8000L)
            renderer.clearLiveFrame()
            onRequestRender()
            openUvcCamera(dev, ctrl, s.frameWidth, s.frameHeight, useYuyv)
        }
    }

    private fun onNv21Frame(nv21: ByteArray, width: Int, height: Int) {
        if (framesSinceOpen.incrementAndGet() == 1) {
            AstroDebugLogger.i("UVC", "FIRST FRAME received: ${width}x${height} (${nv21.size} bytes)")
        }
        val state = _uiState.value
        if (!state.deviceConnected || !state.cameraStreaming || state.frameWidth != width || state.frameHeight != height) {
            _uiState.update {
                it.copy(
                    deviceConnected = true,
                    cameraStreaming = true,
                    frameWidth = width,
                    frameHeight = height
                )
            }
        }
        val now = System.currentTimeMillis()

        fpsFrameCount++
        val elapsed = now - fpsLastTsMs
        if (elapsed >= 1000L) {
            val fps = fpsFrameCount * 1000f / elapsed
            fpsFrameCount = 0
            fpsLastTsMs = now
            _uiState.update {
                it.copy(
                    deviceConnected = true,
                    cameraStreaming = true,
                    liveFps = fps,
                    frameWidth = width,
                    frameHeight = height
                )
            }
        }

        // 1. Live GPU preview
        if (!state.liveStacking) {
            renderer.submitLiveNv21Frame(nv21, width, height)
            onRequestRender()
        }

        // 2a. Hardware MediaCodec MP4 recording + auto-stop limit check
        val shouldRefreshRecUi = (now - lastRecStatsUiTsMs >= 250L)
        if (state.isRecordingMp4) {
            mp4Recorder.enqueueNv21Frame(nv21, width, height)
            val stats = mp4Recorder.getStats()
            if (shouldRefreshRecUi) {
                _uiState.update { it.copy(mp4Stats = stats) }
            }
            val hitFrameLimit = (state.recordingLimitMode == RecordingLimitMode.FRAMES && stats.framesEncoded >= state.frameLimit)
            val hitTimeLimit = (state.recordingLimitMode == RecordingLimitMode.SECONDS && stats.elapsedSec >= state.durationSecLimit)
            if ((hitFrameLimit || hitTimeLimit) && mp4AutoStopPending.compareAndSet(false, true)) {
                mainHandler.post { stopMp4Recording(autoStopped = true) }
            }
        }

        // 2b. Non-blocking SER v3 lossless recording + auto-stop limit check
        if (state.isRecordingSer && !serAutoStopPending.get()) {
            serBridge.enqueueNv21AsRgb8(nv21, width * height * 3 / 2)
            val stats = serBridge.getStats()
            val serSec = if (serStartTsMs > 0L) ((now - serStartTsMs) / 1000f).coerceAtLeast(0f) else 0f
            if (shouldRefreshRecUi) {
                _uiState.update { it.copy(serStats = stats, serElapsedSec = serSec) }
            }
            val hitFrameLimit = (state.recordingLimitMode == RecordingLimitMode.FRAMES && stats.framesEnqueued >= state.frameLimit)
            val hitTimeLimit = (state.recordingLimitMode == RecordingLimitMode.SECONDS && serSec >= state.durationSecLimit)
            if ((hitFrameLimit || hitTimeLimit) && serAutoStopPending.compareAndSet(false, true)) {
                mainHandler.post { stopSerRecording(autoStopped = true) }
            }
        }
        if (shouldRefreshRecUi && (state.isRecordingMp4 || state.isRecordingSer)) {
            lastRecStatsUiTsMs = now
        }

        // 3. Throttled ~10 Hz 256-bin live histogram (live mode)
        if (state.showHistogram && !state.liveStacking && now - lastHistTsMs >= 100L) {
            lastHistTsMs = now
            ispBridge.computeHistogramNv21(nv21, width, height)?.let { bins ->
                _uiState.update { it.copy(histogramBins = bins) }
            }
        }

        // 4. Throttled ~15 Hz 4x/8x Focus Assist PiP + FWHM & Lunar Edge Sharpness (live mode)
        val focus = state.focusAssist
        if (focus.active && !state.liveStacking && now - lastFocusTsMs >= 66L) {
            lastFocusTsMs = now
            val roiSize = if (focus.zoomFactor >= 8) 32 else 64
            ispBridge.analyzeFocusRoiNv21(
                nv21 = nv21,
                width = width,
                height = height,
                centerX = focus.sensorX,
                centerY = focus.sensorY,
                roiSize = roiSize,
                nightVision = state.display.nightVisionMode
            )?.let { res ->
                applyFocusResult(res)
            }
        }

        // 5. Background ISP worker: Dark/Flat calibration or Live Stacking
        val needWorker = (state.calibrationMode != CalibrationCaptureMode.NONE) || state.liveStacking
        if (needWorker && !closed && ispBusy.compareAndSet(false, true)) {
            val frameCopy = nv21.copyOf(width * height * 3 / 2)
            val calMode = state.calibrationMode
            try {
                ispExecutor.execute {
                    try {
                        when (calMode) {
                            CalibrationCaptureMode.DARK -> handleDarkCapture(frameCopy, width, height)
                            CalibrationCaptureMode.FLAT -> handleFlatCapture(frameCopy, width, height)
                            CalibrationCaptureMode.NONE -> {
                                val (accepted, stats) = ispBridge.processFrameNv21(frameCopy, width, height)
                                val curState = _uiState.value
                                val bins = if (accepted && curState.showHistogram) {
                                    ispBridge.computeHistogramStack()
                                } else null
                                val focusRes = if (accepted && curState.focusAssist.active) {
                                    val f = curState.focusAssist
                                    val roiSize = if (f.zoomFactor >= 8) 32 else 64
                                    ispBridge.analyzeFocusRoiStack(
                                        centerX = f.sensorX,
                                        centerY = f.sensorY,
                                        roiSize = roiSize,
                                        nightVision = curState.display.nightVisionMode
                                    )
                                } else null
                                _uiState.update { cur ->
                                    cur.copy(
                                        stackStats = stats,
                                        histogramBins = bins ?: cur.histogramBins
                                    )
                                }
                                if (focusRes != null) {
                                    applyFocusResult(focusRes)
                                }
                                if (accepted) {
                                    renderer.notifyStackUpdated()
                                    onRequestRender()
                                }
                            }
                        }
                    } finally {
                        ispBusy.set(false)
                    }
                }
            } catch (_: RejectedExecutionException) {
                ispBusy.set(false)
            }
        }
    }

    // ==================== Persistent Planetary / Lunar / DSO Scene Presets ====================

    private fun applyPresetConfigToStateOnly(cfg: ScenePresetConfig) {
        _uiState.update { cur ->
            val nextDisplay = cur.display.copy(
                stretchEnabled = cfg.stretchEnabled,
                mtf = cfg.mtf
            )
            renderer.displayState = nextDisplay
            cur.copy(
                activeScene = cfg.scene,
                useYuyvFormat = cfg.useYuyvFormat,
                autoExposure = cfg.autoExposure,
                exposurePercent = cfg.exposurePercent,
                exposureMs = msFromLogPercent(cfg.exposurePercent, cur.exposureMinMs, cur.exposureMaxMs),
                gainPercent = cfg.gainPercent,
                gammaPercent = cfg.gammaPercent,
                brightnessPercent = cfg.brightnessPercent,
                contrastPercent = cfg.contrastPercent,
                sharpnessPercent = cfg.sharpnessPercent,
                autoWhiteBalance = cfg.autoWhiteBalance,
                recordingLimitMode = cfg.limitMode,
                frameLimit = cfg.frameLimit,
                durationSecLimit = cfg.durationSecLimit,
                display = nextDisplay
            )
        }
    }

    fun applyScenePreset(scene: AstroScenePreset) {
        val prevYuyv = _uiState.value.useYuyvFormat
        val cfg = presetStore.loadPreset(scene).copy(useYuyvFormat = prevYuyv)
        presetStore.saveLastActiveScene(scene)
        applyPresetConfigToStateOnly(cfg)

        activeCamera?.let { pushCurrentHardwareParamsToCamera(it) }
        onRequestRender()
        onStatusMessage("已加载【${scene.label}】场景预设")
    }

    fun saveCurrentToActivePreset() {
        val s = _uiState.value
        val cfg = ScenePresetConfig(
            scene = s.activeScene,
            useYuyvFormat = s.useYuyvFormat,
            autoExposure = s.autoExposure,
            exposurePercent = s.exposurePercent,
            gainPercent = s.gainPercent,
            gammaPercent = s.gammaPercent,
            brightnessPercent = s.brightnessPercent,
            contrastPercent = s.contrastPercent,
            sharpnessPercent = s.sharpnessPercent,
            autoWhiteBalance = s.autoWhiteBalance,
            stretchEnabled = s.display.stretchEnabled,
            mtf = s.display.mtf,
            limitMode = s.recordingLimitMode,
            frameLimit = s.frameLimit,
            durationSecLimit = s.durationSecLimit
        )
        presetStore.savePreset(cfg)
        onStatusMessage("已将当前参数持久化保存至【${s.activeScene.label}】预设")
    }

    fun resetActivePresetToDefault() {
        val scene = _uiState.value.activeScene
        val cfg = presetStore.resetPreset(scene)
        applyPresetConfigToStateOnly(cfg)
        activeCamera?.let { pushCurrentHardwareParamsToCamera(it) }
        onRequestRender()
        onStatusMessage("已恢复【${scene.label}】默认预设参数")
    }

    // ==================== Recording Limits & MediaCodec MP4 Recording ====================

    fun setRecordingLimitMode(mode: RecordingLimitMode) {
        _uiState.update { it.copy(recordingLimitMode = mode) }
    }

    fun setFrameLimit(frames: Int) {
        _uiState.update { it.copy(frameLimit = frames.coerceIn(30, 50000)) }
    }

    fun setDurationSecLimit(seconds: Int) {
        _uiState.update { it.copy(durationSecLimit = seconds.coerceIn(5, 3600)) }
    }

    fun toggleMp4Recording() {
        if (_uiState.value.isRecordingMp4) {
            stopMp4Recording(autoStopped = false)
        } else {
            startMp4Recording()
        }
    }

    fun startMp4Recording(): Boolean {
        val s = _uiState.value
        if (s.isRecordingMp4) return true
        val fps = s.liveFps.toInt().coerceIn(15, 60)
        val fileName = mp4Recorder.start(s.frameWidth, s.frameHeight, fps)
        return if (fileName != null) {
            mp4AutoStopPending.set(false)
            lastRecStatsUiTsMs = 0L
            _uiState.update {
                it.copy(
                    isRecordingMp4 = true,
                    mp4Stats = Mp4RecordingStats(fileName = fileName)
                )
            }
            val limitDesc = when (s.recordingLimitMode) {
                RecordingLimitMode.UNLIMITED -> "手动停止"
                RecordingLimitMode.FRAMES -> "满 ${s.frameLimit} 帧自动停"
                RecordingLimitMode.SECONDS -> "满 ${s.durationSecLimit} 秒自动停"
            }
            onStatusMessage("开始 MP4 录像 ($limitDesc): $fileName")
            true
        } else {
            onStatusMessage("MP4 硬件编码器启动失败")
            false
        }
    }

    fun stopMp4Recording(autoStopped: Boolean = false) {
        mp4AutoStopPending.set(false)
        if (!_uiState.value.isRecordingMp4 && !mp4Recorder.isRecording()) return
        val stats = mp4Recorder.stop()
        _uiState.update { it.copy(isRecordingMp4 = false, mp4Stats = stats) }
        val tag = if (autoStopped) "已达上限自动停止 MP4" else "MP4 录像已保存"
        if (stats.fileName.isNotEmpty()) {
            onStatusMessage("$tag: ${stats.fileName} (${stats.framesEncoded} 帧)")
        }
    }

    // ==================== Tap-to-Focus 4x/8x PiP & Sharpness Curve ====================

    private fun applyFocusResult(res: FocusRoiResult) {
        _uiState.update { cur ->
            val f = cur.focusAssist
            val nextFwhmHist = (f.fwhmHistory + res.fwhmPx).takeLast(FOCUS_HISTORY_LIMIT)
            val nextSharpHist = (f.sharpnessHistory + res.edgeSharpness).takeLast(FOCUS_HISTORY_LIMIT)
            val nextBestFwhm = when {
                res.fwhmPx <= 0f -> f.bestFwhmPx
                f.bestFwhmPx <= 0f -> res.fwhmPx
                else -> minOf(f.bestFwhmPx, res.fwhmPx)
            }
            val nextBestSharp = maxOf(f.bestEdgeSharpness, res.edgeSharpness)
            cur.copy(
                focusAssist = f.copy(
                    fwhmPx = res.fwhmPx,
                    bestFwhmPx = nextBestFwhm,
                    edgeSharpness = res.edgeSharpness,
                    bestEdgeSharpness = nextBestSharp,
                    peakLuma = res.peakLuma,
                    fwhmHistory = nextFwhmHist,
                    sharpnessHistory = nextSharpHist,
                    cropBitmap = res.bitmap,
                    cropVersion = f.cropVersion + 1L
                )
            )
        }
    }

    fun onTapFocusPoint(screenNormX: Float, screenNormY: Float) {
        val s = _uiState.value
        val d = s.display
        val (u, v) = screenNormToSensorUv(screenNormX, screenNormY, d)
        val sx = (u.coerceIn(0f, 1f) * (s.frameWidth - 1)).toInt()
        val sy = (v.coerceIn(0f, 1f) * (s.frameHeight - 1)).toInt()
        lastFocusTsMs = 0L

        _uiState.update { cur ->
            cur.copy(
                focusAssist = cur.focusAssist.copy(
                    active = true,
                    centerNormX = screenNormX.coerceIn(0.02f, 0.98f),
                    centerNormY = screenNormY.coerceIn(0.02f, 0.98f),
                    sensorX = sx,
                    sensorY = sy,
                    fwhmPx = 0f,
                    bestFwhmPx = 0f,
                    edgeSharpness = 0f,
                    bestEdgeSharpness = 0f,
                    fwhmHistory = emptyList(),
                    sharpnessHistory = emptyList()
                )
            )
        }
    }

    fun toggleFocusAssist() {
        val cur = _uiState.value.focusAssist
        if (cur.active) {
            closeFocusAssist()
        } else {
            onTapFocusPoint(0.5f, 0.5f)
            onStatusMessage("对焦放大窗已开启：点击画面中任意星点或月面环形山可切换测焦点")
        }
    }

    fun toggleFocusZoom() {
        lastFocusTsMs = 0L
        _uiState.update { cur ->
            val nextZoom = if (cur.focusAssist.zoomFactor >= 8) 4 else 8
            cur.copy(focusAssist = cur.focusAssist.copy(zoomFactor = nextZoom))
        }
    }

    fun cycleFocusMetricMode() {
        _uiState.update { cur ->
            val next = when (cur.focusAssist.metricMode) {
                FocusMetricMode.AUTO_BOTH -> FocusMetricMode.STAR_FWHM
                FocusMetricMode.STAR_FWHM -> FocusMetricMode.LUNAR_EDGE
                FocusMetricMode.LUNAR_EDGE -> FocusMetricMode.AUTO_BOTH
            }
            cur.copy(focusAssist = cur.focusAssist.copy(metricMode = next))
        }
    }

    fun resetFocusPeak() {
        _uiState.update { cur ->
            cur.copy(
                focusAssist = cur.focusAssist.copy(
                    bestFwhmPx = 0f,
                    bestEdgeSharpness = 0f,
                    fwhmHistory = emptyList(),
                    sharpnessHistory = emptyList()
                )
            )
        }
    }

    fun closeFocusAssist() {
        _uiState.update { cur ->
            cur.copy(focusAssist = cur.focusAssist.copy(active = false))
        }
    }

    private fun screenNormToSensorUv(normX: Float, normY: Float, d: RenderDisplayState): Pair<Float, Float> {
        val zoom = d.zoomScale.coerceAtLeast(1f)
        val (scaleX, scaleY) = renderer.getAspectScale(d)
        val cx = ((normX - 0.5f) * scaleX) / zoom - d.panX
        val cy = ((normY - 0.5f) * scaleY) / zoom - d.panY
        val (rx, ry) = when (d.rotationSteps and 3) {
            1 -> -cy to cx
            2 -> -cx to -cy
            3 -> cy to -cx
            else -> cx to cy
        }
        val fx = if (d.flipH) -rx else rx
        val fy = if (d.flipV) -ry else ry
        return (fx + 0.5f) to (fy + 0.5f)
    }

    // ==================== Zoom, Pan, Flip & Rotation ====================

    fun applyTransformGesture(zoomChange: Float, panDxNorm: Float, panDyNorm: Float) {
        updateDisplay { cur ->
            val nextZoom = (cur.zoomScale * zoomChange).coerceIn(1.0f, 8.0f)
            val (scaleX, scaleY) = renderer.getAspectScale(cur)
            val maxPanX = (0.5f - 0.5f * scaleX / nextZoom).coerceAtLeast(0f)
            val maxPanY = (0.5f - 0.5f * scaleY / nextZoom).coerceAtLeast(0f)
            val nextPanX = if (nextZoom <= 1.01f) 0f else (cur.panX + panDxNorm * scaleX / nextZoom).coerceIn(-maxPanX, maxPanX)
            val nextPanY = if (nextZoom <= 1.01f) 0f else (cur.panY + panDyNorm * scaleY / nextZoom).coerceIn(-maxPanY, maxPanY)
            cur.copy(zoomScale = nextZoom, panX = nextPanX, panY = nextPanY)
        }
        onRequestRender()
    }

    fun resetZoomPan() {
        updateDisplay { it.copy(zoomScale = 1.0f, panX = 0.0f, panY = 0.0f) }
        onRequestRender()
    }

    fun toggleFlipH() {
        updateDisplay { it.copy(flipH = !it.flipH) }
        onRequestRender()
    }

    fun toggleFlipV() {
        updateDisplay { it.copy(flipV = !it.flipV) }
        onRequestRender()
    }

    fun rotate90() {
        updateDisplay { it.copy(rotationSteps = (it.rotationSteps + 1) and 3) }
        onRequestRender()
    }

    fun resetOrientation() {
        updateDisplay { it.copy(zoomScale = 1.0f, panX = 0f, panY = 0f, flipH = false, flipV = false, rotationSteps = 0) }
        onRequestRender()
    }

    fun toggleHistogram() {
        _uiState.update { it.copy(showHistogram = !it.showHistogram) }
    }

    // ==================== Hardware UVC Exposure & Enhancement Controls ====================

    private fun msFromLogPercent(percent: Float, minMs: Float, maxMs: Float): Float {
        val lo = minMs.coerceAtLeast(0.05f)
        val hi = maxMs.coerceAtLeast(lo * 1.1f)
        val t = (percent.coerceIn(0f, 100f) / 100f).toDouble()
        return (lo * (hi / lo).toDouble().pow(t)).toFloat().coerceIn(lo, hi)
    }

    private fun logPercentFromMs(ms: Float, minMs: Float, maxMs: Float): Float {
        val lo = minMs.coerceAtLeast(0.05f)
        val hi = maxMs.coerceAtLeast(lo * 1.1f)
        val clamped = ms.coerceIn(lo, hi)
        val denom = ln((hi / lo).toDouble())
        if (denom <= 1e-6) return 50f
        return ((ln((clamped / lo).toDouble()) / denom) * 100.0).toFloat().coerceIn(0f, 100f)
    }

    private fun ensureUvcReflection(uvcClass: Class<*>) {
        if (uvcCameraField == null) {
            uvcCameraField = CameraUVC::class.java.getDeclaredField("mUvcCamera").apply { isAccessible = true }
        }
        if (uvcNativePtrField == null) {
            uvcNativePtrField = uvcClass.getDeclaredField("mNativePtr").apply { isAccessible = true }
        }
        if (uvcExpMinField == null) {
            uvcExpMinField = uvcClass.getDeclaredField("mExposureMin").apply { isAccessible = true }
        }
        if (uvcExpMaxField == null) {
            uvcExpMaxField = uvcClass.getDeclaredField("mExposureMax").apply { isAccessible = true }
        }
        if (uvcUpdateExpLimitMethod == null) {
            uvcUpdateExpLimitMethod = uvcClass.getDeclaredMethod(
                "nativeUpdateExposureLimit", Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
        }
        if (uvcSetExpModeMethod == null) {
            uvcSetExpModeMethod = uvcClass.getDeclaredMethod(
                "nativeSetExposureMode", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
        }
        if (uvcSetExpMethod == null) {
            uvcSetExpMethod = uvcClass.getDeclaredMethod(
                "nativeSetExposure", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
        }
    }

    private fun queryNativeExposureRange(cam: CameraUVC) {
        try {
            val camField = uvcCameraField ?: CameraUVC::class.java.getDeclaredField("mUvcCamera").apply {
                isAccessible = true
                uvcCameraField = this
            }
            val uvc = camField.get(cam) ?: return
            ensureUvcReflection(uvc.javaClass)
            val ptr = uvcNativePtrField!!.getLong(uvc)
            if (ptr == 0L) return

            uvcUpdateExpLimitMethod!!.invoke(uvc, ptr)

            val minExp = uvcExpMinField!!.getInt(uvc)
            val maxExp = uvcExpMaxField!!.getInt(uvc)
            if (maxExp > minExp && maxExp > 0) {
                cachedUvcMinExp = minExp
                cachedUvcMaxExp = maxExp
                cachedExpRangeValid = true
                val minMs = (minExp.coerceAtLeast(1)) * 0.1f
                val maxMs = (maxExp.coerceAtLeast(minExp + 1)) * 0.1f
                AstroDebugLogger.i("UVC", "Exposure range: raw=[$minExp..$maxExp] -> ${minMs}ms..${maxMs}ms")
                _uiState.update { cur ->
                    val syncedMs = msFromLogPercent(cur.exposurePercent, minMs, maxMs)
                    cur.copy(
                        exposureMinMs = minMs,
                        exposureMaxMs = maxMs,
                        exposureRangeKnown = true,
                        exposureMs = syncedMs
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Query hardware exposure range failed: ${e.message}")
        }
    }

    private fun pushCurrentHardwareParamsToCamera(cam: CameraUVC) {
        runCatching { queryNativeExposureRange(cam) }
        val s = _uiState.value
        runCatching { applyNativeUvcExposure(cam, s.autoExposure, s.exposureMs) }
        runCatching { cam.setGain(s.gainPercent.toInt()) }
        runCatching { cam.setGamma(s.gammaPercent.toInt()) }
        runCatching { cam.setBrightness(s.brightnessPercent.toInt()) }
        runCatching { cam.setContrast(s.contrastPercent.toInt()) }
        runCatching { cam.setSharpness(s.sharpnessPercent.toInt()) }
        runCatching { cam.setAutoWhiteBalance(s.autoWhiteBalance) }
    }

    fun setExposure(auto: Boolean, percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        val cur = _uiState.value
        val targetMs = msFromLogPercent(clamped, cur.exposureMinMs, cur.exposureMaxMs)
        _uiState.update {
            it.copy(
                autoExposure = auto,
                exposurePercent = clamped,
                exposureMs = targetMs
            )
        }
        val cam = activeCamera ?: return
        applyNativeUvcExposure(cam, auto, targetMs)
    }

    fun setShutterTimeMs(requestedMs: Float) {
        val cur = _uiState.value
        val clampedMs = requestedMs.coerceIn(cur.exposureMinMs, cur.exposureMaxMs)
        val pct = logPercentFromMs(clampedMs, cur.exposureMinMs, cur.exposureMaxMs)
        _uiState.update {
            it.copy(
                autoExposure = false,
                exposurePercent = pct,
                exposureMs = clampedMs
            )
        }
        if (cur.exposureRangeKnown && requestedMs > cur.exposureMaxMs * 1.01f) {
            onStatusMessage("已限制到当前目镜硬件上限 ${"%.1f".format(cur.exposureMaxMs)} ms，更长曝光请配合实时叠加")
        }
        val cam = activeCamera ?: return
        applyNativeUvcExposure(cam, auto = false, targetMs = clampedMs)
    }

    fun setGain(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        _uiState.update { it.copy(gainPercent = clamped) }
        runCatching { activeCamera?.setGain(clamped.toInt()) }
    }

    fun setGamma(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        _uiState.update { it.copy(gammaPercent = clamped) }
        runCatching { activeCamera?.setGamma(clamped.toInt()) }
    }

    fun setBrightness(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        _uiState.update { it.copy(brightnessPercent = clamped) }
        runCatching { activeCamera?.setBrightness(clamped.toInt()) }
    }

    fun setContrast(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        _uiState.update { it.copy(contrastPercent = clamped) }
        runCatching { activeCamera?.setContrast(clamped.toInt()) }
    }

    fun setSharpness(percent: Float) {
        val clamped = percent.coerceIn(0f, 100f)
        _uiState.update { it.copy(sharpnessPercent = clamped) }
        runCatching { activeCamera?.setSharpness(clamped.toInt()) }
    }

    fun setAutoWhiteBalance(enabled: Boolean) {
        _uiState.update { it.copy(autoWhiteBalance = enabled) }
        runCatching { activeCamera?.setAutoWhiteBalance(enabled) }
    }

    fun resetHardwareEnhancements() {
        val cam = activeCamera
        runCatching {
            cam?.resetGain()
            cam?.resetGamma()
            cam?.resetBrightness()
            cam?.resetContrast()
            cam?.resetSharpness()
            cam?.setAutoWhiteBalance(true)
            if (cam != null) applyNativeUvcExposure(cam, auto = true, targetMs = 10f)
        }
        _uiState.update {
            val defaultMs = msFromLogPercent(50f, it.exposureMinMs, it.exposureMaxMs)
            it.copy(
                autoExposure = true, exposurePercent = 50f, exposureMs = defaultMs, gainPercent = 20f,
                gammaPercent = 50f, brightnessPercent = 50f, contrastPercent = 50f,
                sharpnessPercent = 50f, autoWhiteBalance = true
            )
        }
        onStatusMessage("已重置硬件曝光与图像增强参数")
    }

    private fun applyNativeUvcExposure(cam: CameraUVC, auto: Boolean, targetMs: Float) {
        try {
            val camField = uvcCameraField ?: CameraUVC::class.java.getDeclaredField("mUvcCamera").apply {
                isAccessible = true
                uvcCameraField = this
            }
            val uvc = camField.get(cam) ?: return
            ensureUvcReflection(uvc.javaClass)
            val ptr = uvcNativePtrField!!.getLong(uvc)
            if (ptr == 0L) return

            uvcSetExpModeMethod!!.invoke(null, ptr, if (auto) 8 else 1)

            if (!auto) {
                if (!cachedExpRangeValid) {
                    uvcUpdateExpLimitMethod!!.invoke(uvc, ptr)
                    val minExp = uvcExpMinField!!.getInt(uvc)
                    val maxExp = uvcExpMaxField!!.getInt(uvc)
                    if (maxExp > minExp && maxExp > 0) {
                        cachedUvcMinExp = minExp
                        cachedUvcMaxExp = maxExp
                        cachedExpRangeValid = true
                    }
                }
                if (cachedExpRangeValid && cachedUvcMaxExp > cachedUvcMinExp) {
                    // UVC CT_EXPOSURE_TIME_ABSOLUTE_CONTROL unit is 100 us (0.1 ms)
                    val absVal = (targetMs * 10f).roundToInt().coerceIn(cachedUvcMinExp, cachedUvcMaxExp)
                    uvcSetExpMethod!!.invoke(null, ptr, absVal)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Hardware exposure control unsupported: ${e.message}")
        }
    }

    // ==================== Calibration, Live Stacking, MTF, SER ====================

    private fun handleDarkCapture(nv21: ByteArray, width: Int, height: Int) {
        val count = ispBridge.addDarkFrameNv21(nv21, width, height)
        if (count >= calTargetFrames.get()) {
            val ok = ispBridge.finalizeMasterDark()
            _uiState.update {
                it.copy(calibrationMode = CalibrationCaptureMode.NONE, calibrationProgress = count, hasMasterDark = ok)
            }
            onStatusMessage(if (ok) "Master Dark 暗场校准已启用" else "暗场合成失败")
        } else {
            _uiState.update { it.copy(calibrationProgress = count) }
        }
    }

    private fun handleFlatCapture(nv21: ByteArray, width: Int, height: Int) {
        val count = ispBridge.addFlatFrameNv21(nv21, width, height)
        if (count >= calTargetFrames.get()) {
            val ok = ispBridge.finalizeMasterFlat()
            _uiState.update {
                it.copy(calibrationMode = CalibrationCaptureMode.NONE, calibrationProgress = count, hasMasterFlat = ok)
            }
            onStatusMessage(if (ok) "Master Flat 平场校准已启用" else "平场合成失败")
        } else {
            _uiState.update { it.copy(calibrationProgress = count) }
        }
    }

    fun startDarkCapture(frameCount: Int = 10) {
        calTargetFrames.set(frameCount)
        ispBridge.clearCalibrationStaging()
        _uiState.update {
            it.copy(
                calibrationMode = CalibrationCaptureMode.DARK,
                calibrationProgress = 0,
                calibrationTarget = frameCount,
                hasMasterDark = false
            )
        }
    }

    fun startFlatCapture(frameCount: Int = 10) {
        calTargetFrames.set(frameCount)
        ispBridge.clearCalibrationStaging()
        _uiState.update {
            it.copy(
                calibrationMode = CalibrationCaptureMode.FLAT,
                calibrationProgress = 0,
                calibrationTarget = frameCount,
                hasMasterFlat = false
            )
        }
    }

    fun clearCalibration() {
        if (closed) return
        try {
            ispExecutor.execute {
                ispBridge.clearCalibration()
                _uiState.update { it.copy(hasMasterDark = false, hasMasterFlat = false) }
                onStatusMessage("已清除暗场/平场校准")
            }
        } catch (_: RejectedExecutionException) {
            // Shutting down
        }
    }

    fun toggleLiveStacking() {
        val enable = !_uiState.value.liveStacking
        if (enable) ispBridge.resetStack()
        updateDisplay { it.copy(inputMode = if (enable) 1 else 2) }
        _uiState.update { it.copy(liveStacking = enable, stackStats = StackStats()) }
        onRequestRender()
    }

    fun triggerAutoStretch() {
        if (closed) return
        try {
            ispExecutor.execute {
                val mtf = ispBridge.computeAutoStretch(targetBackground = 0.20f, shadowSigma = 2.8f)
                if (mtf != null) {
                    updateDisplay { it.copy(stretchEnabled = true, mtf = mtf) }
                    onRequestRender()
                } else {
                    onStatusMessage("请先开启实时叠加采集至少 1 帧后再自动拉伸")
                }
            }
        } catch (_: RejectedExecutionException) {
            // Shutting down
        }
    }

    fun updateMtf(mtf: MtfStretchParams) {
        updateDisplay { it.copy(stretchEnabled = true, mtf = mtf) }
        onRequestRender()
    }

    fun toggleNightVision() {
        updateDisplay { it.copy(nightVisionMode = !it.nightVisionMode) }
        onRequestRender()
    }

    fun toggleReticle() {
        updateDisplay { it.copy(showReticle = !it.showReticle) }
        onRequestRender()
    }

    fun startSerRecording(pfd: ParcelFileDescriptor): Boolean {
        if (serStopping.get()) {
            runCatching { pfd.close() }
            onStatusMessage("上一条 SER 录像正在写入收尾，请稍候")
            return false
        }
        val s = _uiState.value
        val cfg = SerRecordingConfig(width = s.frameWidth, height = s.frameHeight)
        val ok = serBridge.startWithFileDescriptor(pfd, cfg)
        if (ok) {
            serAutoStopPending.set(false)
            lastRecStatsUiTsMs = 0L
            activePfd = pfd
            serStartTsMs = System.currentTimeMillis()
            _uiState.update { it.copy(isRecordingSer = true, serElapsedSec = 0f) }
            onStatusMessage("开始 SER v3 无损录像 (${s.frameWidth}×${s.frameHeight})")
        } else {
            runCatching { pfd.close() }
            onStatusMessage("SER 无损录像启动失败")
        }
        return ok
    }

    fun stopSerRecording(autoStopped: Boolean = false) {
        serAutoStopPending.set(false)
        if (!_uiState.value.isRecordingSer && activePfd == null) return
        val pfdToClose = activePfd
        activePfd = null
        serStartTsMs = 0L
        _uiState.update { it.copy(isRecordingSer = false, serElapsedSec = 0f) }

        val finalizeTask = Runnable {
            try {
                serBridge.stop()
                runCatching { pfdToClose?.close() }
                val stats = serBridge.getStats()
                _uiState.update { it.copy(serStats = stats) }
                val tag = if (autoStopped) "已达上限自动停止 SER" else "SER 录像已保存"
                if (stats.framesWritten > 0) {
                    onStatusMessage("$tag: ${stats.framesWritten} 帧")
                }
            } finally {
                serStopping.set(false)
            }
        }

        if (serStopping.compareAndSet(false, true)) {
            if (closed) {
                finalizeTask.run()
            } else {
                onStatusMessage("正在保存 SER 文件...")
                try {
                    serCloseExecutor.execute(finalizeTask)
                } catch (_: RejectedExecutionException) {
                    finalizeTask.run()
                }
            }
        }
    }

    private fun updateDisplay(transform: (RenderDisplayState) -> RenderDisplayState) {
        _uiState.update { cur ->
            val next = transform(cur.display)
            renderer.displayState = next
            cur.copy(display = next)
        }
    }

    override fun close() {
        closed = true
        cancelPendingRetry()
        closeActiveCamera(closeCtrlBlock = true)
        mp4Recorder.close()
        resetCameraClient()
        serCloseExecutor.shutdown()
        runCatching { serCloseExecutor.awaitTermination(5000L, TimeUnit.MILLISECONDS) }
        ispExecutor.shutdownNow()
        runCatching { ispExecutor.awaitTermination(800L, TimeUnit.MILLISECONDS) }
    }

    companion object {
        private const val TAG = "UvcEyepieceCtrl"
        private const val FOCUS_HISTORY_LIMIT = 60
    }
}
