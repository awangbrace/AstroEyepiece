package com.astro.eyepiece.voice

import android.Manifest
import com.astro.eyepiece.debug.AstroDebugLogger
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Dual-mode continuous voice shutter:
 * 1) Primary: Android native SpeechRecognizer (prefers Android 13+ on-device recognizer, then system service)
 *    for exact Chinese/English keyword matching ("拍照", "快门", "茄子", "开始录像", "停止录像").
 * 2) Automatic offline fallback: Direct in-app AudioRecord acoustic voice/clap shutter using the app's own
 *    RECORD_AUDIO permission whenever the system SpeechRecognizer service is missing, restricted, or returns
 *    ERROR_INSUFFICIENT_PERMISSIONS / repeated network errors.
 */
class VoiceShutterController(
    private val context: Context,
    private val onTriggerPhoto: () -> Unit,
    private val onTriggerStartRecord: () -> Unit,
    private val onTriggerStopRecord: () -> Unit,
    private val onStatusMessage: (String) -> Unit
) {
    private enum class ListenMode {
        NONE,
        SPEECH_RECOGNIZER,
        ACOUSTIC_FALLBACK
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var mode = ListenMode.NONE
    private var enabled = false
    private var paused = false
    @Volatile
    private var lastTriggerElapsedMs = 0L
    private var consecutiveNetworkErrors = 0

    // Direct AudioRecord fallback state (per-thread token avoids stale finally clearing new thread)
    @Volatile
    private var acousticRunToken: AtomicBoolean? = null
    private var acousticThread: Thread? = null

    private val _isEnabled = MutableStateFlow(false)
    val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()

    private val restartRunnable = Runnable {
        if (enabled && !paused && mode == ListenMode.SPEECH_RECOGNIZER) {
            beginSpeechListeningInternal()
        }
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveNetworkErrors = 0
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (handleMatches(matches)) {
                scheduleRestart(RESTART_AFTER_TRIGGER_MS)
            }
        }

        override fun onResults(results: Bundle?) {
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            handleMatches(matches)
            scheduleRestart(RESTART_NORMAL_MS)
        }

        override fun onError(error: Int) {
            AstroDebugLogger.w("Voice", "SpeechRecognizer onError=$error hasMic=${hasRecordAudioPermission()}")
            if (!enabled || paused || mode != ListenMode.SPEECH_RECOGNIZER) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    if (hasRecordAudioPermission()) {
                        // App itself HAS RECORD_AUDIO; the system SpeechRecognition service lacks permission or blocked it.
                        switchToAcousticFallback("系统语音服务无权限或受限，已切换本地离线声控快门（喊「拍」或拍手即可拍照）")
                    } else {
                        stopInternal(notify = false)
                        onStatusMessage("缺少麦克风权限，语音拍照已关闭")
                    }
                }
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                    switchToAcousticFallback("系统语音识别不可用，已切换本地离线声控快门（喊「拍」或拍手即可拍照）")
                }
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> {
                    consecutiveNetworkErrors++
                    if (consecutiveNetworkErrors >= 2) {
                        switchToAcousticFallback("语音服务无网络，已切换本地离线声控快门（喊「拍」或拍手即可拍照）")
                    } else {
                        scheduleRestart(RESTART_ERROR_MS)
                    }
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    scheduleRestart(RESTART_NORMAL_MS)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    recreateRecognizer()
                    scheduleRestart(RESTART_BUSY_MS)
                }
                else -> {
                    scheduleRestart(RESTART_ERROR_MS)
                }
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun start() {
        mainHandler.post {
            if (!hasRecordAudioPermission()) {
                onStatusMessage("请先在系统设置中授予麦克风权限")
                _isEnabled.value = false
                return@post
            }
            enabled = true
            paused = false
            consecutiveNetworkErrors = 0
            _isEnabled.value = true

            val canUseOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            val canUseSystemSpeech = SpeechRecognizer.isRecognitionAvailable(context)

            if (canUseOnDevice || canUseSystemSpeech) {
                mode = ListenMode.SPEECH_RECOGNIZER
                onStatusMessage("语音拍照已开启：说「拍照」或「快门」即可抓拍")
                beginSpeechListeningInternal()
            } else {
                switchToAcousticFallback("系统未安装语音识别服务，已启用本地离线声控快门（喊「拍」或拍手即可拍照）")
            }
        }
    }

    fun stop() {
        mainHandler.post {
            stopInternal(notify = true)
        }
    }

    fun pause() {
        mainHandler.post {
            paused = true
            mainHandler.removeCallbacks(restartRunnable)
            if (mode == ListenMode.SPEECH_RECOGNIZER) {
                runCatching { recognizer?.cancel() }
            } else if (mode == ListenMode.ACOUSTIC_FALLBACK) {
                stopAcousticThread()
            }
        }
    }

    fun resume() {
        mainHandler.post {
            if (!enabled) return@post
            paused = false
            when (mode) {
                ListenMode.SPEECH_RECOGNIZER -> scheduleRestart(RESTART_NORMAL_MS)
                ListenMode.ACOUSTIC_FALLBACK -> startAcousticThread()
                ListenMode.NONE -> Unit
            }
        }
    }

    fun release() {
        mainHandler.post {
            enabled = false
            paused = false
            mode = ListenMode.NONE
            _isEnabled.value = false
            mainHandler.removeCallbacks(restartRunnable)
            destroyRecognizer()
            stopAcousticThread()
        }
    }

    private fun stopInternal(notify: Boolean) {
        enabled = false
        paused = false
        mode = ListenMode.NONE
        _isEnabled.value = false
        mainHandler.removeCallbacks(restartRunnable)
        destroyRecognizer()
        stopAcousticThread()
        if (notify) {
            onStatusMessage("语音拍照已关闭")
        }
    }

    private fun switchToAcousticFallback(reasonMessage: String) {
        if (!enabled) return
        mainHandler.removeCallbacks(restartRunnable)
        destroyRecognizer()
        if (!hasRecordAudioPermission()) {
            stopInternal(notify = false)
            onStatusMessage("缺少麦克风权限，语音拍照已关闭")
            return
        }
        mode = ListenMode.ACOUSTIC_FALLBACK
        AstroDebugLogger.i("Voice", "Switched to ACOUSTIC_FALLBACK: $reasonMessage")
        onStatusMessage(reasonMessage)
        if (!paused) {
            startAcousticThread()
        }
    }

    private fun createBestRecognizer(): SpeechRecognizer {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }.apply {
            setRecognitionListener(recognitionListener)
        }
    }

    private fun beginSpeechListeningInternal() {
        if (!enabled || paused || mode != ListenMode.SPEECH_RECOGNIZER) return
        mainHandler.removeCallbacks(restartRunnable)
        if (recognizer == null) {
            recognizer = runCatching { createBestRecognizer() }.getOrNull()
            if (recognizer == null) {
                switchToAcousticFallback("语音识别初始化失败，已切换本地离线声控快门（喊「拍」或拍手即可拍照）")
                return
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        runCatching {
            recognizer?.startListening(intent)
        }.onFailure {
            switchToAcousticFallback("系统语音服务启动受限，已切换本地离线声控快门（喊「拍」或拍手即可拍照）")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAcousticThread() {
        if (acousticRunToken?.get() == true) return
        if (!hasRecordAudioPermission()) return
        val myToken = AtomicBoolean(true)
        acousticRunToken = myToken
        val worker = Thread({
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufBytes = maxOf(minBuf, sampleRate / 10 * 2) // >= 100ms

            var audioRecord: AudioRecord? = null
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufBytes
                )
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    audioRecord.release()
                    audioRecord = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        channelConfig,
                        audioFormat,
                        bufBytes
                    )
                }
                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    mainHandler.post {
                        stopInternal(notify = false)
                        onStatusMessage("麦克风被其他应用占用或初始化失败")
                    }
                    return@Thread
                }

                audioRecord.startRecording()
                val pcm = ShortArray(640) // 40ms @ 16kHz
                var noiseFloorDb = -48.0
                val startElapsed = SystemClock.elapsedRealtime()
                var loudStreak = 0

                while (myToken.get()) {
                    val read = audioRecord.read(pcm, 0, pcm.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = pcm[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / read).coerceAtLeast(1.0)
                    val db = 20.0 * log10(rms / 32768.0)

                    val now = SystemClock.elapsedRealtime()
                    val warmedUp = (now - startElapsed) >= 500L

                    // Adaptive noise floor (faster convergence during warmup, slow EMA afterwards)
                    val alpha = if (!warmedUp) 0.25 else if (db < noiseFloorDb + 10.0) 0.05 else 0.005
                    noiseFloorDb = noiseFloorDb * (1.0 - alpha) + db * alpha

                    if (warmedUp) {
                        val aboveFloor = db - noiseFloorDb
                        if (aboveFloor >= 16.0 && db >= -26.0) {
                            loudStreak++
                            if (loudStreak >= 2 && (now - lastTriggerElapsedMs) >= ACOUSTIC_COOLDOWN_MS) {
                                lastTriggerElapsedMs = now
                                loudStreak = 0
                                mainHandler.post {
                                    if (myToken.get() && enabled && !paused) {
                                        onTriggerPhoto()
                                    }
                                }
                            }
                        } else {
                            loudStreak = 0
                        }
                    }
                }
            } catch (_: SecurityException) {
                if (myToken.get()) {
                    mainHandler.post {
                        stopInternal(notify = false)
                        onStatusMessage("麦克风录音权限被系统拦截，请在应用权限中设为「始终/使用中允许」")
                    }
                }
            } catch (_: Exception) {
                if (myToken.get()) {
                    mainHandler.post {
                        if (enabled) {
                            stopInternal(notify = false)
                            onStatusMessage("本地声控快门异常中断，请重试")
                        }
                    }
                }
            } finally {
                runCatching {
                    audioRecord?.stop()
                    audioRecord?.release()
                }
                myToken.set(false)
                if (acousticRunToken === myToken) {
                    acousticRunToken = null
                }
            }
        }, "AstroAcousticShutter")
        acousticThread = worker
        worker.start()
    }

    private fun stopAcousticThread() {
        acousticRunToken?.set(false)
        acousticRunToken = null
        val worker = acousticThread
        acousticThread = null
        if (worker != null) {
            worker.interrupt()
            if (Thread.currentThread() !== worker) {
                runCatching { worker.join(300L) }
            }
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!enabled || paused || mode != ListenMode.SPEECH_RECOGNIZER) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun recreateRecognizer() {
        destroyRecognizer()
        if (enabled && !paused && mode == ListenMode.SPEECH_RECOGNIZER) {
            recognizer = runCatching { createBestRecognizer() }.getOrNull()
        }
    }

    private fun destroyRecognizer() {
        runCatching {
            recognizer?.cancel()
            recognizer?.destroy()
        }
        recognizer = null
    }

    private fun handleMatches(matches: List<String>?): Boolean {
        if (matches.isNullOrEmpty()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerElapsedMs < COOLDOWN_MS) return false

        for (raw in matches) {
            val text = raw.trim().lowercase(Locale.ROOT)
            if (text.isEmpty()) continue

            if (STOP_RECORD_KEYWORDS.any { text.contains(it) }) {
                lastTriggerElapsedMs = now
                onTriggerStopRecord()
                return true
            }
            if (START_RECORD_KEYWORDS.any { text.contains(it) }) {
                lastTriggerElapsedMs = now
                onTriggerStartRecord()
                return true
            }
            if (PHOTO_KEYWORDS.any { text.contains(it) }) {
                lastTriggerElapsedMs = now
                onTriggerPhoto()
                return true
            }
        }
        return false
    }

    companion object {
        private const val COOLDOWN_MS = 1500L
        private const val ACOUSTIC_COOLDOWN_MS = 1800L
        private const val RESTART_NORMAL_MS = 300L
        private const val RESTART_AFTER_TRIGGER_MS = 900L
        private const val RESTART_BUSY_MS = 1000L
        private const val RESTART_ERROR_MS = 1500L

        private val PHOTO_KEYWORDS = listOf(
            "拍照", "拍一张", "照相", "快门", "茄子", "抓拍", "拍一下",
            "photo", "cheese", "capture", "snap"
        )
        private val START_RECORD_KEYWORDS = listOf("开始录像", "开始录制")
        private val STOP_RECORD_KEYWORDS = listOf("停止录像", "停止录制", "结束录像")
    }
}
