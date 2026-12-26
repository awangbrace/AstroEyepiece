package com.astro.eyepiece.ui

import kotlin.math.abs
import kotlin.math.roundToInt

import android.opengl.GLSurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.astro.eyepiece.camera.AstroScenePreset
import com.astro.eyepiece.camera.CalibrationCaptureMode
import com.astro.eyepiece.camera.EyepieceUiState
import com.astro.eyepiece.camera.FocusAssistState
import com.astro.eyepiece.camera.FocusMetricMode
import com.astro.eyepiece.camera.RecordingLimitMode
import com.astro.eyepiece.isp.MtfStretchParams
import com.astro.eyepiece.renderer.AstroGlRenderer
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private val NightVisionColors = darkColorScheme(
    primary = Color(0xFFFF5252),
    onPrimary = Color.Black,
    secondary = Color(0xFFFF8A80),
    onSecondary = Color.Black,
    background = Color.Black,
    onBackground = Color(0xFFFF6E6E),
    surface = Color(0xFF0A0000),
    onSurface = Color(0xFFFF6E6E),
    surfaceVariant = Color(0xE01A0000),
    onSurfaceVariant = Color(0xFFFF8A80),
    outline = Color(0xFF8E2424)
)

private val AstroDarkColors = darkColorScheme(
    primary = Color(0xFF4FC3F7),
    onPrimary = Color(0xFF001E2C),
    secondary = Color(0xFF81D4FA),
    onSecondary = Color(0xFF001E2C),
    background = Color(0xFF05070B),
    onBackground = Color(0xFFF5F8FA),
    surface = Color(0xFF0E131C),
    onSurface = Color(0xFFF5F8FA),
    surfaceVariant = Color(0xE0141B26),
    onSurfaceVariant = Color(0xFFE2E8F0),
    outline = Color(0xFF475569)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EyepieceViewerScreen(
    state: EyepieceUiState,
    histogramBinsFlow: StateFlow<FloatArray>,
    focusAssistFlow: StateFlow<FocusAssistState>,
    statusBanner: String?,
    voiceShutterEnabled: Boolean,
    shutterFlashTick: Int,
    debugLogs: List<String>,
    onCopyDebugLogs: () -> Unit,
    onClearDebugLogs: () -> Unit,
    renderer: AstroGlRenderer,
    onBindGlSurface: (GLSurfaceView) -> Unit,
    onTakePhoto: () -> Unit,
    onToggleUsbConnection: () -> Unit,
    onReconnectUsb: () -> Unit,
    onToggleVoiceShutter: () -> Unit,
    onTapFocusPoint: (normX: Float, normY: Float) -> Unit,
    onToggleFocusAssist: () -> Unit,
    onToggleFocusZoom: () -> Unit,
    onCycleFocusMetricMode: () -> Unit,
    onResetFocusPeak: () -> Unit,
    onCloseFocusAssist: () -> Unit,
    onToggleMp4Record: () -> Unit,
    onSetRecordingLimitMode: (RecordingLimitMode) -> Unit,
    onSetFrameLimit: (Int) -> Unit,
    onSetDurationSecLimit: (Int) -> Unit,
    onApplyScenePreset: (AstroScenePreset) -> Unit,
    onSaveCurrentPreset: () -> Unit,
    onResetActivePreset: () -> Unit,
    onTransformGesture: (zoomChange: Float, panDxNorm: Float, panDyNorm: Float) -> Unit,
    onResetZoomPan: () -> Unit,
    onSelectResolution: (Int, Int) -> Unit,
    onSelectFormatYuyv: (Boolean) -> Unit,
    onToggleFlipH: () -> Unit,
    onToggleFlipV: () -> Unit,
    onRotate90: () -> Unit,
    onResetOrientation: () -> Unit,
    onToggleHistogram: () -> Unit,
    onSetExposure: (Boolean, Float) -> Unit,
    onSetShutterTimeMs: (Float) -> Unit,
    onSetGain: (Float) -> Unit,
    onSetGamma: (Float) -> Unit,
    onSetBrightness: (Float) -> Unit,
    onSetContrast: (Float) -> Unit,
    onSetSharpness: (Float) -> Unit,
    onSetAutoWb: (Boolean) -> Unit,
    onResetHardware: () -> Unit,
    onToggleLiveStack: () -> Unit,
    onAutoStretch: () -> Unit,
    onUpdateMtf: (MtfStretchParams) -> Unit,
    onSetStretchEnabled: (Boolean) -> Unit,
    onResetMtfStretch: () -> Unit,
    onCaptureDark: () -> Unit,
    onCaptureFlat: () -> Unit,
    onClearCalibration: () -> Unit,
    onToggleSerRecord: () -> Unit,
    onToggleNightVision: () -> Unit,
    onToggleReticle: () -> Unit
) {
    var drawerExpanded by remember { mutableStateOf(true) }
    var selectedTab by remember { mutableIntStateOf(0) }
    var viewportSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showShutterFlash by remember { mutableStateOf(false) }
    var showDebugLogDialog by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }
    val colors = if (state.display.nightVisionMode) NightVisionColors else AstroDarkColors

    LaunchedEffect(shutterFlashTick) {
        if (shutterFlashTick > 0) {
            showShutterFlash = true
            delay(180)
            showShutterFlash = false
        }
    }

    MaterialTheme(colorScheme = colors) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black,
            contentColor = MaterialTheme.colorScheme.onSurface
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportSize = it }
            ) {
                // 1. Full-screen OpenGL ES 3.0 viewfinder + pinch-zoom / pan / single-tap focus / double-tap reset
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        GLSurfaceView(ctx).apply {
                            setEGLContextClientVersion(3)
                            setRenderer(renderer)
                            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                            onBindGlSurface(this)
                        }
                    }
                )

                var lastTransformTsMs by remember { mutableLongStateOf(0L) }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                if (abs(zoom - 1f) > 0.005f || abs(pan.x) > 1f || abs(pan.y) > 1f) {
                                    lastTransformTsMs = SystemClock.uptimeMillis()
                                }
                                val w = viewportSize.width.coerceAtLeast(1).toFloat()
                                val h = viewportSize.height.coerceAtLeast(1).toFloat()
                                onTransformGesture(zoom, pan.x / w, pan.y / h)
                            }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { offset ->
                                    if (SystemClock.uptimeMillis() - lastTransformTsMs < 250L) return@detectTapGestures
                                    val w = viewportSize.width.coerceAtLeast(1).toFloat()
                                    val h = viewportSize.height.coerceAtLeast(1).toFloat()
                                    onTapFocusPoint(offset.x / w, offset.y / h)
                                },
                                onDoubleTap = { onResetZoomPan() }
                            )
                        }
                )

                // Viewfinder focus target box marker (subscribes locally to focusAssistFlow)
                if (state.focusAssistActive) {
                    FocusTargetOverlay(
                        focusAssistFlow = focusAssistFlow,
                        nightVision = state.display.nightVisionMode
                    )
                }

                // Dark-adaptation-friendly subtle red border flash on snapshot capture
                if (showShutterFlash) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .border(4.dp, Color(0xCCFF5252))
                    )
                }

                // 2. Top HUD status bar
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val fmt = if (state.useYuyvFormat) "YUYV" else "MJPEG"
                        val shutterHud = if (state.autoExposure) "AE" else formatShutterCompact(state.exposureMs)
                        Text(
                            text = if (state.deviceConnected) {
                                "[${state.activeScene.label}] ${state.frameWidth}×${state.frameHeight} $fmt · $shutterHud · ${"%.1f".format(state.liveFps)} FPS"
                            } else {
                                "[${state.activeScene.label}] ${state.deviceName}"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (voiceShutterEnabled) {
                            Text(
                                text = "语音待命",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.display.zoomScale > 1.02f) {
                            Text(
                                text = "${"%.1f".format(state.display.zoomScale)}×",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.liveStacking) {
                            Text(
                                text = "叠加 ${state.stackStats.framesAccepted} | FWHM ${"%.2f".format(state.stackStats.lastFwhm)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.calibrationMode != CalibrationCaptureMode.NONE) {
                            val label = if (state.calibrationMode == CalibrationCaptureMode.DARK) "暗场" else "平场"
                            Text(
                                text = "采集$label ${state.calibrationProgress}/${state.calibrationTarget}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (state.isRecordingMp4) {
                            val limitSuffix = when (state.recordingLimitMode) {
                                RecordingLimitMode.UNLIMITED -> ""
                                RecordingLimitMode.FRAMES -> "/${state.frameLimit}帧"
                                RecordingLimitMode.SECONDS -> "/${state.durationSecLimit}s"
                            }
                            Text(
                                text = "MP4 ${state.mp4Stats.framesEncoded}帧 · ${"%.1f".format(state.mp4Stats.elapsedSec)}s$limitSuffix",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFFF5252)
                            )
                        }
                        if (state.isRecordingSer) {
                            val limitSuffix = when (state.recordingLimitMode) {
                                RecordingLimitMode.UNLIMITED -> ""
                                RecordingLimitMode.FRAMES -> "/${state.frameLimit}帧"
                                RecordingLimitMode.SECONDS -> "/${state.durationSecLimit}s"
                            }
                            Text(
                                text = "SER ${state.serStats.framesWritten}帧 · ${"%.1f".format(state.serElapsedSec)}s$limitSuffix",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color(0xFFFF5252)
                            )
                        }
                    }

                    if (!statusBanner.isNullOrBlank()) {
                        Text(
                            text = statusBanner,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier
                                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                                .padding(horizontal = 14.dp, vertical = 5.dp)
                        )
                    }
                }

                // 3. Left floating quick-action rail (scrollable on compact screens)
                Column(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 12.dp, top = 14.dp, bottom = 14.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(28.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(28.dp))
                        .padding(vertical = 8.dp, horizontal = 6.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    FilledIconButton(
                        onClick = onTakePhoto,
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        )
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = "拍照保存 PNG", modifier = Modifier.size(26.dp))
                    }

                    IconButton(onClick = onToggleUsbConnection, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = if (state.deviceConnected) Icons.Default.Usb else Icons.Default.UsbOff,
                            contentDescription = if (state.deviceConnected) "断开 USB 设备" else "连接 USB 设备",
                            tint = if (state.deviceConnected) Color(0xFF00E676) else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleVoiceShutter, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = if (voiceShutterEnabled) Icons.Default.Mic else Icons.Default.MicOff,
                            contentDescription = "语音拍照开关",
                            tint = if (voiceShutterEnabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleFocusAssist, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.CenterFocusStrong,
                            contentDescription = "4x/8x 对焦放大窗",
                            tint = if (state.focusAssistActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleMp4Record, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = if (state.isRecordingMp4) Icons.Default.StopCircle else Icons.Default.Videocam,
                            contentDescription = "MP4 录像",
                            tint = if (state.isRecordingMp4) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleSerRecord, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = if (state.isRecordingSer) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                            contentDescription = "SER 无损录像",
                            tint = if (state.isRecordingSer) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleLiveStack, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.Layers,
                            contentDescription = "实时叠加",
                            tint = if (state.liveStacking) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleHistogram, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.BarChart,
                            contentDescription = "256-bin 实时直方图",
                            tint = if (state.showHistogram) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleReticle, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.GpsFixed,
                            contentDescription = "电子分划板",
                            tint = if (state.display.showReticle) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = { showGuideDialog = true }, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                            contentDescription = "拍摄说明",
                            tint = if (showGuideDialog) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = { showDebugLogDialog = true }, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = "调试日志",
                            tint = if (showDebugLogDialog) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = onToggleNightVision, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = Icons.Default.Bedtime,
                            contentDescription = "暗夜红光模式",
                            tint = if (state.display.nightVisionMode) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }

                    IconButton(onClick = { drawerExpanded = !drawerExpanded }, modifier = Modifier.size(44.dp)) {
                        Icon(
                            imageVector = if (drawerExpanded) Icons.Default.ChevronRight else Icons.Default.Tune,
                            contentDescription = "展开/收起控制台",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(25.dp)
                        )
                    }
                }

                // 4. Top-left 4x/8x Pixel Focus Assist PiP + FWHM & Lunar Sharpness Curve
                if (state.focusAssistActive) {
                    FocusAssistPipCard(
                        focusAssistFlow = focusAssistFlow,
                        nightVision = state.display.nightVisionMode,
                        onToggleZoom = onToggleFocusZoom,
                        onCycleMode = onCycleFocusMetricMode,
                        onResetPeak = onResetFocusPeak,
                        onClose = onCloseFocusAssist,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 66.dp, top = 50.dp)
                    )
                }

                // 5. Bottom-left live 256-bin Histogram overlay card
                if (state.showHistogram) {
                    LiveHistogramCard(
                        histogramBinsFlow = histogramBinsFlow,
                        mtf = state.display.mtf,
                        nightVision = state.display.nightVisionMode,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 82.dp, bottom = 10.dp)
                    )
                }

                // 6. Right scrollable 5-tab control drawer
                if (drawerExpanded) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 10.dp, top = 52.dp, bottom = 10.dp)
                            .width(316.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                            .padding(10.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            listOf("曝光", "拉伸", "画面", "录制", "校准").forEachIndexed { idx, title ->
                                val selected = selectedTab == idx
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .background(
                                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                                            RoundedCornerShape(8.dp)
                                        )
                                        .border(
                                            1.dp,
                                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                            RoundedCornerShape(8.dp)
                                        )
                                        .clickable { selectedTab = idx }
                                        .padding(vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }

                        when (selectedTab) {
                            0 -> {
                                // Quick Scene Preset switcher right at the top of Exposure tab
                                Text("场景预设 (持久化)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    AstroScenePreset.entries.forEach { scene ->
                                        val selected = state.activeScene == scene
                                        Surface(
                                            onClick = { onApplyScenePreset(scene) },
                                            modifier = Modifier.weight(1f),
                                            shape = RoundedCornerShape(8.dp),
                                            color = if (selected) MaterialTheme.colorScheme.primary else Color(0xFF1A2230),
                                            border = BorderStroke(
                                                1.dp,
                                                if (selected) MaterialTheme.colorScheme.primary else Color(0xFF334155)
                                            )
                                        ) {
                                            Box(
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text(
                                                    text = scene.label,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedButton(onClick = onSaveCurrentPreset, modifier = Modifier.weight(1.3f)) {
                                        Text("保存至【${state.activeScene.label}】", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                    }
                                    OutlinedButton(onClick = onResetActivePreset, modifier = Modifier.weight(0.7f)) {
                                        Text("恢复默认", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurface)
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("硬件自动曝光", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                    Switch(checked = state.autoExposure, onCheckedChange = { onSetExposure(it, state.exposurePercent) })
                                }

                                // Shutter Speed selector (exact UVC exposure time in ms / 1/Ns / s)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("快门时间", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                        Text(
                                            text = if (state.autoExposure) "自动曝光" else formatShutterDetail(state.exposureMs),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    val rangeLabel = if (state.exposureRangeKnown) {
                                        "硬件范围: ${formatShutterCompact(state.exposureMinMs)} ~ ${formatShutterCompact(state.exposureMaxMs)}（对数精调）"
                                    } else {
                                        "默认范围: ${formatShutterCompact(state.exposureMinMs)} ~ ${formatShutterCompact(state.exposureMaxMs)}（接入目镜后自动读取）"
                                    }
                                    Text(
                                        text = rangeLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )

                                    val shutterRow1 = listOf(
                                        "1ms" to 1.0f,
                                        "4ms" to 4.0f,
                                        "1/60s" to 16.67f,
                                        "1/15s" to 66.67f
                                    )
                                    val shutterRow2 = listOf(
                                        "0.1s" to 100f,
                                        "0.25s" to 250f,
                                        "0.5s" to 500f,
                                        "1s" to 1000f
                                    )
                                    listOf(shutterRow1, shutterRow2).forEach { rowPresets ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            rowPresets.forEach { (label, ms) ->
                                                val supported = !state.exposureRangeKnown ||
                                                    (ms >= state.exposureMinMs * 0.9f && ms <= state.exposureMaxMs * 1.05f)
                                                val selected = !state.autoExposure &&
                                                    abs(state.exposureMs - ms) / ms.coerceAtLeast(0.1f) < 0.12f
                                                val bgColor = when {
                                                    selected -> MaterialTheme.colorScheme.primary
                                                    supported -> MaterialTheme.colorScheme.surfaceVariant
                                                    else -> MaterialTheme.colorScheme.surface.copy(alpha = 0.35f)
                                                }
                                                val txtColor = when {
                                                    selected -> MaterialTheme.colorScheme.onPrimary
                                                    supported -> MaterialTheme.colorScheme.onSurface
                                                    else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .background(bgColor, RoundedCornerShape(8.dp))
                                                        .border(
                                                            1.dp,
                                                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.4f),
                                                            RoundedCornerShape(8.dp)
                                                        )
                                                        .clickable(enabled = supported) { onSetShutterTimeMs(ms) }
                                                        .padding(vertical = 6.dp),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = txtColor,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Slider(
                                        value = state.exposurePercent,
                                        onValueChange = { onSetExposure(false, it) },
                                        valueRange = 0f..100f
                                    )

                                    if (!state.autoExposure && state.exposureMs >= state.exposureMaxMs * 0.95f) {
                                        Text(
                                            text = "已接近硬件单帧上限，更长曝光请配合「实时叠加」",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                LabeledSlider("硬件增益 Gain", state.gainPercent, true, onSetGain)
                                LabeledSlider("伽马 Gamma", state.gammaPercent, true, onSetGamma)
                                LabeledSlider("亮度 Brightness", state.brightnessPercent, true, onSetBrightness)
                                LabeledSlider("对比度 Contrast", state.contrastPercent, true, onSetContrast)
                                LabeledSlider("锐度 Sharpness", state.sharpnessPercent, true, onSetSharpness)

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("自动白平衡", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                    Switch(checked = state.autoWhiteBalance, onCheckedChange = onSetAutoWb)
                                }
                                OutlinedButton(onClick = onResetHardware, modifier = Modifier.fillMaxWidth()) {
                                    Text("重置硬件参数", color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                            1 -> {
                                val mtf = state.display.mtf
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("启用 MTF 拉伸", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                                    Switch(checked = state.display.stretchEnabled, onCheckedChange = onSetStretchEnabled)
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("MTF 拉伸曲线", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton(onClick = onAutoStretch) {
                                        Text("自动拉伸", color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                Text("黑场 Black: ${"%.3f".format(mtf.blackPoint)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Slider(
                                    value = mtf.blackPoint,
                                    onValueChange = { onUpdateMtf(mtf.copy(blackPoint = it.coerceAtMost(mtf.whitePoint - 0.01f))) },
                                    valueRange = 0f..0.8f
                                )
                                Text("中灰 Midtones: ${"%.3f".format(mtf.midtones)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Slider(
                                    value = mtf.midtones,
                                    onValueChange = { onUpdateMtf(mtf.copy(midtones = it)) },
                                    valueRange = 0.01f..0.99f
                                )
                                Text("白场 White: ${"%.3f".format(mtf.whitePoint)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Slider(
                                    value = mtf.whitePoint,
                                    onValueChange = { onUpdateMtf(mtf.copy(whitePoint = it.coerceAtLeast(mtf.blackPoint + 0.01f))) },
                                    valueRange = 0.2f..1.0f
                                )
                                OutlinedButton(onClick = onResetMtfStretch, modifier = Modifier.fillMaxWidth()) {
                                    Text("关闭并重置拉伸", color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                            2 -> {
                                Text("USB 设备连接", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = onToggleUsbConnection,
                                        modifier = Modifier.weight(1f),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = if (state.deviceConnected) Color(0xFFB71C1C) else MaterialTheme.colorScheme.primary
                                        )
                                    ) {
                                        Text(
                                            text = if (state.deviceConnected) "断开设备" else "连接设备",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                    if (state.deviceConnected) {
                                        OutlinedButton(
                                            onClick = onReconnectUsb,
                                            modifier = Modifier.weight(0.75f)
                                        ) {
                                            Text("重连", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                        }
                                    }
                                }

                                Text("视频格式", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    FilterChip(
                                        selected = !state.useYuyvFormat,
                                        onClick = { onSelectFormatYuyv(false) },
                                        label = { Text("MJPEG (高帧率)") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    FilterChip(
                                        selected = state.useYuyvFormat,
                                        onClick = { onSelectFormatYuyv(true) },
                                        label = { Text("YUYV (无损)") },
                                        modifier = Modifier.weight(1f)
                                    )
                                }

                                Text("分辨率切换", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                state.availableSizes.chunked(2).forEach { pairRow ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        pairRow.forEach { (w, h) ->
                                            val selected = (state.frameWidth == w && state.frameHeight == h)
                                            FilterChip(
                                                selected = selected,
                                                onClick = { onSelectResolution(w, h) },
                                                label = { Text("${w}×${h}", style = MaterialTheme.typography.labelSmall) },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }

                                Text(
                                    "画面方向 (旋转 ${state.display.rotationSteps * 90}° | 缩放 ${"%.1f".format(state.display.zoomScale)}×)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    FilterChip(
                                        selected = state.display.flipH,
                                        onClick = onToggleFlipH,
                                        label = { Text("水平翻转", style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.weight(1f)
                                    )
                                    FilterChip(
                                        selected = state.display.flipV,
                                        onClick = onToggleFlipV,
                                        label = { Text("垂直翻转", style = MaterialTheme.typography.labelSmall) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    OutlinedButton(onClick = onRotate90, modifier = Modifier.weight(1f)) {
                                        Text("旋转 90°", color = MaterialTheme.colorScheme.onSurface)
                                    }
                                    OutlinedButton(onClick = onResetOrientation, modifier = Modifier.weight(1f)) {
                                        Text("复位视角", color = MaterialTheme.colorScheme.onSurface)
                                    }
                                }
                                Text(
                                    "提示：单击星点或月面弹出对焦放大窗，双指缩放平移，双击复位",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            3 -> {
                                // Recording & Auto-Stop Limit Tab
                                Text("录像控制 (MP4 / SER v3)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                Button(
                                    onClick = onToggleMp4Record,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (state.isRecordingMp4) Color(0xFFFF5252) else MaterialTheme.colorScheme.primary
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (state.isRecordingMp4) "停止 MP4 录像 (${state.mp4Stats.framesEncoded} 帧)" else "开始 MediaCodec MP4 录像")
                                }
                                OutlinedButton(
                                    onClick = onToggleSerRecord,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        if (state.isRecordingSer) "停止 SER 无损录像 (${state.serStats.framesWritten} 帧)" else "开始 SER v3 无损录像",
                                        color = if (state.isRecordingSer) Color(0xFFFF5252) else MaterialTheme.colorScheme.onSurface
                                    )
                                }

                                Text("自动停止策略 (MP4 与 SER 共用)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    RecordingLimitMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = state.recordingLimitMode == mode,
                                            onClick = { onSetRecordingLimitMode(mode) },
                                            label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }

                                if (state.recordingLimitMode == RecordingLimitMode.FRAMES) {
                                    Text("目标帧数上限: ${state.frameLimit} 帧", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(300, 1000, 3000, 5000).forEach { count ->
                                            FilterChip(
                                                selected = state.frameLimit == count,
                                                onClick = { onSetFrameLimit(count) },
                                                label = { Text("$count", style = MaterialTheme.typography.labelSmall) },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                } else if (state.recordingLimitMode == RecordingLimitMode.SECONDS) {
                                    Text("目标时长上限: ${state.durationSecLimit} 秒", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(15, 30, 60, 180).forEach { sec ->
                                            FilterChip(
                                                selected = state.durationSecLimit == sec,
                                                onClick = { onSetDurationSecLimit(sec) },
                                                label = { Text("${sec}s", style = MaterialTheme.typography.labelSmall) },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }

                                Text(
                                    "MP4 视频自动保存至系统相册 Movies/AstroEyepiece 目录",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            4 -> {
                                Text(
                                    "暗场: ${if (state.hasMasterDark) "已启用" else "未采集"}  |  平场: ${if (state.hasMasterFlat) "已启用" else "未采集"}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Button(
                                    onClick = onCaptureDark,
                                    enabled = state.calibrationMode == CalibrationCaptureMode.NONE,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("采集 Master Dark (10 帧)") }
                                Button(
                                    onClick = onCaptureFlat,
                                    enabled = state.calibrationMode == CalibrationCaptureMode.NONE,
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("采集 Master Flat (10 帧)") }
                                OutlinedButton(onClick = onClearCalibration, modifier = Modifier.fillMaxWidth()) {
                                    Text("清除校准帧", color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
                if (showGuideDialog) {
                    ShootingGuideDialog(
                        nightVision = state.display.nightVisionMode,
                        onDismiss = { showGuideDialog = false }
                    )
                }

                if (showDebugLogDialog) {
                    DebugLogDialog(
                        logs = debugLogs,
                        nightVision = state.display.nightVisionMode,
                        onDismiss = { showDebugLogDialog = false },
                        onCopy = onCopyDebugLogs,
                        onClear = onClearDebugLogs
                    )
                }
            }
        }
    }
}

@Composable
private fun ShootingGuideDialog(
    nightVision: Boolean,
    onDismiss: () -> Unit
) {
    var guideTab by remember { mutableIntStateOf(0) }
    val bgColor = if (nightVision) Color(0xF5140404) else Color(0xF210141C)
    val cardBg = if (nightVision) Color(0xFF1F0808) else Color(0xFF161C26)
    val accent = MaterialTheme.colorScheme.primary
    val bodyColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
    val mutedColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .fillMaxHeight(0.86f)
                .background(bgColor, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.MenuBook,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "天文电子目镜拍摄指南",
                        style = MaterialTheme.typography.titleSmall,
                        color = accent,
                        fontWeight = FontWeight.Bold
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = MaterialTheme.colorScheme.onSurface)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("快速上手", "场景选择", "实时叠加", "暗场与平场").forEachIndexed { idx, label ->
                    val selected = guideTab == idx
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                if (selected) accent else cardBg,
                                RoundedCornerShape(8.dp)
                            )
                            .border(
                                1.dp,
                                if (selected) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                RoundedCornerShape(8.dp)
                            )
                            .clickable { guideTab = idx }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (guideTab) {
                    0 -> {
                        GuideSectionCard(
                            title = "1. 连接与分辨率建议",
                            body = "插入 USB 电子目镜并授予权限后会自动出图。寻星、对焦阶段建议先用 640×480（帧率高、响应快），目标套准后再切高分辨率；如遇异常重连失败，可点击左侧重连图标或重新插拔 USB。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "2. 精准对焦（点按放大窗）",
                            body = "点击画面中任意星点或月面环形山，左上角会弹出 4x/8x 像素放大窗与曲线。拍星点时调焦让 FWHM 数值尽量小；拍月面时切到「月面锐度」并让曲线达到最高峰，随后锁紧调焦座。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "3. 常用手势与无触碰拍摄",
                            body = "• 双指缩放 / 拖动画面，双击恢复 1x 居中\n• 左侧语音图标：支持喊「拍照」「快门」或离线拍手抓拍，避免碰触望远镜引起抖动\n• 左侧月亮图标：开启暗夜红光模式，保护夜间暗视觉",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                    }
                    1 -> {
                        GuideSectionCard(
                            title = "普通模式（白天地面 / 观鸟 / 测试）",
                            body = "自动曝光、关闭拉伸与叠加，还原自然色彩。白天使用无需采集暗场或平场，也不要开启实时叠加。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "行星模式（木星 / 土星 / 火星）",
                            body = "行星亮度高且只占画面中心极小区域。使用极短曝光控制不过曝，直接录制 MP4 或 SER 无损视频供后期幸运成像叠图；无需暗场、平场与实时叠加。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "月球模式（环形山 / 月海）",
                            body = "使用短曝光保留明暗交界线细节，点按环形山边缘对焦。适合单张 PNG 抓拍或 SER/MP4 录像；仅在传感器灰尘黑斑明显时才需补拍平场。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "深空模式（M31 / 星云 / 星团）",
                            body = "曝光拉至 200–500 ms 并适当提高增益，配合暗场校准 + 实时叠加 + MTF 拉伸使用，逐步浮现肉眼不可见的暗弱细节。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                    }
                    2 -> {
                        GuideSectionCard(
                            title = "什么是实时叠加（Live Stacking）？",
                            body = "将多帧短曝光画面自动对齐并按 32 位浮点求平均：随机噪声相互抵消，真实天体信号不断增强。叠加 N 帧后信噪比约提升 √N 倍（例如 16 帧噪声降为 1/4），暗弱星云会随帧数增加逐渐浮现。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "使用前提与自动拒帧",
                            body = "底层需要画面中至少检测到 6 颗清晰星点作为对齐锚点，因此仅适合深空天体（不适合月面和行星）。若遇到刮风抖动或云层遮挡导致星点模糊，引擎会自动丢弃该帧不污染结果。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "M31 等暗弱目标找星实战步骤",
                            body = "1) 先对准附近亮星（如仙女座 β 星）用放大窗对好焦并锁紧调焦座\n2) 先用低倍光学目镜或寻星镜将目标粗套至中心，再换电子目镜\n3) 切到「深空」预设，保持 640×480、曝光拉满 500 ms、拉高增益，并在「拉伸」页把中灰点略向左拖，让暗弱亮核显现出来微调构图\n4) 套准后盖盖子采 10 帧暗场，再开启实时叠加；叠到 20–50 帧以上点击「自动拉伸」即可看到外围结构",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                    }
                    3 -> {
                        GuideSectionCard(
                            title = "暗场（Dark）— 消除热噪与固定彩点",
                            body = "• 适用场景：深空实时叠加必拍（高增益/长曝光收益最明显）；白天、行星、月球不需要。\n• 拍法：保持当前曝光、增益和分辨率完全不变，盖紧望远镜盖或目镜盖确保全黑，点击「采集暗场」连拍 10 帧即可。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "平场（Flat）— 消除边缘暗角与灰尘暗斑",
                            body = "• 适用场景：拍摄 M31 等大面积星云/星系强烈建议；普通观星或灰尘不明显时可选。\n• 拍法：保持当前对焦位置与相机旋转角度不变，在镜口蒙一张白纸对着平板白屏（或对准黄昏均匀天空），调低曝光让画面呈均匀中等亮灰（切勿过曝死白），点击「采集平场」连拍 10 帧。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                        GuideSectionCard(
                            title = "何时需要清除重拍？",
                            body = "暗场和平场仅在开启「实时叠加」时生效。若切换了分辨率、大幅改了曝光/增益（影响暗场），或拔插旋转了相机角度（影响平场），请点击「清除校准」重新采集，避免引入反色斑点。",
                            cardBg = cardBg, accent = accent, bodyColor = bodyColor
                        )
                    }
                }
            }

            Text(
                text = "提示：所有照片保存至系统相册 Pictures/AstroEyepiece，MP4 保存至 Movies/AstroEyepiece。",
                style = MaterialTheme.typography.labelSmall,
                color = mutedColor
            )
        }
    }
}

@Composable
private fun GuideSectionCard(
    title: String,
    body: String,
    cardBg: Color,
    accent: Color,
    bodyColor: Color
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(cardBg, RoundedCornerShape(10.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = accent,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodySmall,
            color = bodyColor,
            lineHeight = 18.sp
        )
    }
}

@Composable
private fun DebugLogDialog(
    logs: List<String>,
    nightVision: Boolean,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onClear: () -> Unit
) {
    val dialogBg = if (nightVision) Color(0xF5140404) else Color(0xF210141C)
    val boxBg = if (nightVision) Color(0xFF0A0000) else Color(0xFF070A0F)
    val boxBorder = if (nightVision) Color(0xFF6E1A1A) else Color(0xFF263238)
    val logTextColor = if (nightVision) Color(0xFFFF8A80) else Color(0xFFB0BEC5)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .fillMaxHeight(0.84f)
                .background(dialogBg, RoundedCornerShape(14.dp))
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "实时调试日志 (${logs.size} 条)",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = MaterialTheme.colorScheme.onSurface)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(onClick = onCopy, modifier = Modifier.weight(1f), contentPadding = PaddingValues(vertical = 6.dp)) {
                    Text("一键复制日志", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(onClick = onClear, modifier = Modifier.weight(0.55f), contentPadding = PaddingValues(vertical = 6.dp)) {
                    Text("清空", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                }
            }

            val scroll = rememberScrollState()
            LaunchedEffect(logs.size) {
                scroll.scrollTo(scroll.maxValue)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(boxBg, RoundedCornerShape(8.dp))
                    .border(1.dp, boxBorder, RoundedCornerShape(8.dp))
                    .padding(8.dp)
                    .verticalScroll(scroll)
            ) {
                val logText = remember(logs) {
                    if (logs.isEmpty()) "暂无日志，插拔或点击连接 USB 电子目镜后会实时显示..." else logs.joinToString("\n")
                }
                Text(
                    text = logText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = logTextColor
                )
            }
        }
    }
}

@Composable
private fun FocusTargetOverlay(
    focusAssistFlow: StateFlow<FocusAssistState>,
    nightVision: Boolean
) {
    val focus by focusAssistFlow.collectAsState()
    if (!focus.active) return
    val markerColor = if (nightVision) Color(0xFFFF5252) else Color(0xFF00E676)
    Canvas(modifier = Modifier.fillMaxSize()) {
        val cx = focus.centerNormX * size.width
        val cy = focus.centerNormY * size.height
        val boxHalf = if (focus.zoomFactor >= 8) 20f else 32f
        drawRect(
            color = markerColor,
            topLeft = Offset(cx - boxHalf, cy - boxHalf),
            size = Size(boxHalf * 2f, boxHalf * 2f),
            style = Stroke(width = 2f)
        )
        drawLine(markerColor.copy(alpha = 0.7f), Offset(cx - 8f, cy), Offset(cx + 8f, cy), strokeWidth = 1.5f)
        drawLine(markerColor.copy(alpha = 0.7f), Offset(cx, cy - 8f), Offset(cx, cy + 8f), strokeWidth = 1.5f)
    }
}

@Composable
private fun FocusAssistPipCard(
    focusAssistFlow: StateFlow<FocusAssistState>,
    nightVision: Boolean,
    onToggleZoom: () -> Unit,
    onCycleMode: () -> Unit,
    onResetPeak: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val focus by focusAssistFlow.collectAsState()
    if (!focus.active) return
    val fwhmColor = if (nightVision) Color(0xFFFF8A80) else Color(0xFF4FC3F7)
    val sharpColor = if (nightVision) Color(0xFFFF5252) else Color(0xFFFFD54F)
    val crosshairColor = if (nightVision) Color(0xAAFF5252) else Color(0xAA00E676)

    val modeLabel = when (focus.metricMode) {
        FocusMetricMode.AUTO_BOTH -> "双曲线"
        FocusMetricMode.STAR_FWHM -> "星点FWHM"
        FocusMetricMode.LUNAR_EDGE -> "月面锐度"
    }

    Column(
        modifier = modifier
            .width(236.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(14.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${focus.zoomFactor}× 像素放大",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                        .clickable { onToggleZoom() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
                Text(
                    text = modeLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(6.dp))
                        .clickable { onCycleMode() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onResetPeak, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "重置对焦曲线", tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "关闭对焦窗", tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(16.dp))
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(104.dp)
                    .background(Color.Black, RoundedCornerShape(8.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            ) {
                val bmp = focus.cropBitmap
                val ver = focus.cropVersion
                val imageBitmap = remember(bmp, ver) { bmp?.asImageBitmap() }
                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (imageBitmap != null && ver > 0L) {
                        drawImage(
                            image = imageBitmap,
                            dstOffset = IntOffset.Zero,
                            dstSize = IntSize(size.width.toInt(), size.height.toInt()),
                            filterQuality = FilterQuality.None
                        )
                    }
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    drawLine(crosshairColor, Offset(cx - 12f, cy), Offset(cx - 3f, cy), strokeWidth = 1f)
                    drawLine(crosshairColor, Offset(cx + 3f, cy), Offset(cx + 12f, cy), strokeWidth = 1f)
                    drawLine(crosshairColor, Offset(cx, cy - 12f), Offset(cx, cy - 3f), strokeWidth = 1f)
                    drawLine(crosshairColor, Offset(cx, cy + 3f), Offset(cx, cy + 12f), strokeWidth = 1f)
                }
                if (focus.peakLuma >= 252f) {
                    Text(
                        text = "过曝",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(3.dp)
                            .background(Color(0xCCFF1744), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "FWHM (越小越锐)",
                    style = MaterialTheme.typography.labelSmall,
                    color = fwhmColor
                )
                Text(
                    text = if (focus.fwhmPx > 0f) "${"%.2f".format(focus.fwhmPx)} px" else "--",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (focus.bestFwhmPx > 0f) "最佳 ${"%.2f".format(focus.bestFwhmPx)}" else "最佳 --",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "月面锐度 (越大越锐)",
                    style = MaterialTheme.typography.labelSmall,
                    color = sharpColor
                )
                Text(
                    text = "${"%.1f".format(focus.edgeSharpness)} / 峰 ${"%.1f".format(focus.bestEdgeSharpness)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        val dash = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f) }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                .padding(horizontal = 4.dp, vertical = 4.dp)
        ) {
            val w = size.width
            val h = size.height

            val showSharp = focus.metricMode == FocusMetricMode.AUTO_BOTH || focus.metricMode == FocusMetricMode.LUNAR_EDGE
            val showFwhm = focus.metricMode == FocusMetricMode.AUTO_BOTH || focus.metricMode == FocusMetricMode.STAR_FWHM

            if (showSharp && focus.sharpnessHistory.size >= 2) {
                val maxS = maxOf(focus.bestEdgeSharpness, focus.sharpnessHistory.maxOrNull() ?: 1f, 10f)
                val stepX = w / (focus.sharpnessHistory.size - 1).coerceAtLeast(1)
                val path = Path()
                focus.sharpnessHistory.forEachIndexed { idx, v ->
                    val x = idx * stepX
                    val y = h - (v / maxS).coerceIn(0f, 1f) * h
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color = sharpColor, style = Stroke(width = 2f))
                val peakY = h - (focus.bestEdgeSharpness / maxS).coerceIn(0f, 1f) * h
                drawLine(sharpColor.copy(alpha = 0.45f), Offset(0f, peakY), Offset(w, peakY), strokeWidth = 1f, pathEffect = dash)
            }

            if (showFwhm && focus.fwhmHistory.size >= 2) {
                val valid = focus.fwhmHistory.filter { it > 0f }
                if (valid.isNotEmpty()) {
                    val maxF = maxOf(valid.maxOrNull() ?: 10f, 6f)
                    val stepX = w / (focus.fwhmHistory.size - 1).coerceAtLeast(1)
                    val path = Path()
                    var started = false
                    focus.fwhmHistory.forEachIndexed { idx, v ->
                        if (v > 0f) {
                            val x = idx * stepX
                            val y = h - (v / maxF).coerceIn(0f, 1f) * h
                            if (!started) {
                                path.moveTo(x, y)
                                started = true
                            } else {
                                path.lineTo(x, y)
                            }
                        }
                    }
                    if (started) {
                        drawPath(path, color = fwhmColor, style = Stroke(width = 2f))
                    }
                    if (focus.bestFwhmPx > 0f) {
                        val bestY = h - (focus.bestFwhmPx / maxF).coerceIn(0f, 1f) * h
                        drawLine(fwhmColor.copy(alpha = 0.5f), Offset(0f, bestY), Offset(w, bestY), strokeWidth = 1f, pathEffect = dash)
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveHistogramCard(
    histogramBinsFlow: StateFlow<FloatArray>,
    mtf: MtfStretchParams,
    nightVision: Boolean,
    modifier: Modifier = Modifier
) {
    val bins by histogramBinsFlow.collectAsState()
    val barColor = if (nightVision) Color(0xFFFF5252) else Color(0xFF4FC3F7)
    val midColor = if (nightVision) Color(0xFFFF8A80) else Color(0xFFFFD54F)
    val clipColor = Color(0xFFFF5252)

    Column(
        modifier = modifier
            .width(216.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = "256-bin 实时直方图 (Log)",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
        ) {
            val w = size.width
            val h = size.height
            val step = w / 256f

            for (i in 0 until minOf(256, bins.size)) {
                val bh = (bins[i].coerceIn(0f, 1f)) * h
                if (bh > 0.5f) {
                    val x = i * step
                    drawLine(
                        color = barColor.copy(alpha = 0.85f),
                        start = Offset(x, h),
                        end = Offset(x, h - bh),
                        strokeWidth = step.coerceAtLeast(1f)
                    )
                }
            }

            val bx = mtf.blackPoint.coerceIn(0f, 1f) * w
            val wx = mtf.whitePoint.coerceIn(0f, 1f) * w
            val mx = bx + (wx - bx) * mtf.midtones.coerceIn(0f, 1f)

            drawLine(color = clipColor, start = Offset(bx, 0f), end = Offset(bx, h), strokeWidth = 1.5f)
            drawLine(color = midColor, start = Offset(mx, 0f), end = Offset(mx, h), strokeWidth = 1.5f)
            drawLine(color = Color.White.copy(alpha = 0.85f), start = Offset(wx, 0f), end = Offset(wx, h), strokeWidth = 1.5f)
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    value: Float,
    enabled: Boolean,
    onValueChange: (Float) -> Unit
) {
    Text(
        text = "$label: ${value.toInt()}%",
        style = MaterialTheme.typography.labelMedium,
        color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    )
    Slider(
        value = value,
        enabled = enabled,
        onValueChange = onValueChange,
        valueRange = 0f..100f
    )
}

private fun formatShutterCompact(ms: Float): String {
    return when {
        ms >= 1000f -> "${"%.2f".format(ms / 1000f)}s"
        ms >= 100f -> "${ms.roundToInt()}ms"
        ms >= 10f -> "1/${(1000f / ms).roundToInt()}s"
        ms >= 1f -> "1/${(1000f / ms).roundToInt()}s"
        else -> "${"%.2f".format(ms)}ms"
    }
}

private fun formatShutterDetail(ms: Float): String {
    return when {
        ms >= 1000f -> "${"%.2f".format(ms / 1000f)} s"
        ms >= 100f -> "${ms.roundToInt()} ms (1/${(1000f / ms).roundToInt()}s)"
        ms >= 1f -> "${"%.1f".format(ms)} ms (1/${(1000f / ms).roundToInt()}s)"
        else -> "${"%.2f".format(ms)} ms (1/${(1000f / ms).roundToInt()}s)"
    }
}
