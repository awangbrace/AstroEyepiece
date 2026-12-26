package com.astro.eyepiece.debug

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight in-app debug logger for UVC camera / exposure / voice shutter diagnostics.
 * Coalesces UI snapshot copies so high-frequency log bursts do not repeatedly copy the ring buffer.
 */
object AstroDebugLogger {
    private const val MAX_LINES = 800
    private const val PUBLISH_DEBOUNCE_MS = 100L

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val publishScheduled = AtomicBoolean(false)
    private val publishRunnable = Runnable {
        publishScheduled.set(false)
        val snapshot = synchronized(lock) { buffer.toList() }
        _lines.value = snapshot
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun w(tag: String, msg: String) = append("W", tag, msg)
    fun e(tag: String, msg: String, tr: Throwable? = null) {
        val full = if (tr != null) "$msg | ${tr.javaClass.simpleName}: ${tr.message}" else msg
        append("E", tag, full)
    }

    private fun append(level: String, tag: String, msg: String) {
        when (level) {
            "E" -> Log.e(tag, msg)
            "W" -> Log.w(tag, msg)
            else -> Log.i(tag, msg)
        }
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "$ts [$level/$tag] $msg"
        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
        }
        if (publishScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(publishRunnable, PUBLISH_DEBOUNCE_MS)
        }
    }

    fun clear() {
        mainHandler.removeCallbacks(publishRunnable)
        publishScheduled.set(false)
        synchronized(lock) {
            buffer.clear()
        }
        _lines.value = emptyList()
    }

    fun buildReport(context: Context): String {
        val pkgInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val verName = pkgInfo?.versionName ?: "unknown"
        val header = buildString {
            appendLine("=== AstroEyepiece Debug Log ===")
            appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("App: ${context.packageName} v$verName")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("================================")
        }
        val body = synchronized(lock) { buffer.joinToString("\n") }
        return header + body
    }

    fun copyToClipboard(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("AstroEyepiece Log", buildReport(context)))
            true
        }.getOrDefault(false)
    }
}
