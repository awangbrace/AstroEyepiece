package com.astro.eyepiece.camera

import android.content.Context
import com.astro.eyepiece.isp.MtfStretchParams

enum class AstroScenePreset(val key: String, val label: String) {
    NORMAL("normal", "普通"),
    PLANETARY("planetary", "行星"),
    LUNAR("lunar", "月面"),
    DSO("dso", "深空")
}

enum class RecordingLimitMode(val label: String) {
    UNLIMITED("不限"),
    FRAMES("按帧数"),
    SECONDS("按时长")
}

data class ScenePresetConfig(
    val scene: AstroScenePreset,
    val useYuyvFormat: Boolean,
    val autoExposure: Boolean,
    val exposurePercent: Float,
    val gainPercent: Float,
    val gammaPercent: Float,
    val brightnessPercent: Float,
    val contrastPercent: Float,
    val sharpnessPercent: Float,
    val autoWhiteBalance: Boolean,
    val stretchEnabled: Boolean,
    val mtf: MtfStretchParams,
    val limitMode: RecordingLimitMode,
    val frameLimit: Int,
    val durationSecLimit: Int
)

/**
 * SharedPreferences-backed persistent storage for Planetary / Lunar / DSO scene presets.
 */
class AstroPresetStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadLastActiveScene(): AstroScenePreset {
        val key = prefs.getString(KEY_LAST_SCENE, null)
        return AstroScenePreset.entries.firstOrNull { it.key == key } ?: AstroScenePreset.NORMAL
    }

    fun saveLastActiveScene(scene: AstroScenePreset) {
        prefs.edit().putString(KEY_LAST_SCENE, scene.key).apply()
    }

    fun loadPreset(scene: AstroScenePreset): ScenePresetConfig {
        val def = defaultPreset(scene)
        val p = "${scene.key}_"
        if (!prefs.contains("${p}saved")) return def
        return ScenePresetConfig(
            scene = scene,
            useYuyvFormat = prefs.getBoolean("${p}yuyv", def.useYuyvFormat),
            autoExposure = prefs.getBoolean("${p}autoExp", def.autoExposure),
            exposurePercent = prefs.getFloat("${p}exp", def.exposurePercent),
            gainPercent = prefs.getFloat("${p}gain", def.gainPercent),
            gammaPercent = prefs.getFloat("${p}gamma", def.gammaPercent),
            brightnessPercent = prefs.getFloat("${p}bright", def.brightnessPercent),
            contrastPercent = prefs.getFloat("${p}contrast", def.contrastPercent),
            sharpnessPercent = prefs.getFloat("${p}sharp", def.sharpnessPercent),
            autoWhiteBalance = prefs.getBoolean("${p}awb", def.autoWhiteBalance),
            stretchEnabled = prefs.getBoolean("${p}stretch", def.stretchEnabled),
            mtf = MtfStretchParams(
                blackPoint = prefs.getFloat("${p}mtfB", def.mtf.blackPoint),
                midtones = prefs.getFloat("${p}mtfM", def.mtf.midtones),
                whitePoint = prefs.getFloat("${p}mtfW", def.mtf.whitePoint)
            ),
            limitMode = RecordingLimitMode.entries.getOrElse(
                prefs.getInt("${p}limitMode", def.limitMode.ordinal)
            ) { def.limitMode },
            frameLimit = prefs.getInt("${p}frameLimit", def.frameLimit),
            durationSecLimit = prefs.getInt("${p}secLimit", def.durationSecLimit)
        )
    }

    fun savePreset(config: ScenePresetConfig) {
        val p = "${config.scene.key}_"
        prefs.edit()
            .putBoolean("${p}saved", true)
            .putBoolean("${p}yuyv", config.useYuyvFormat)
            .putBoolean("${p}autoExp", config.autoExposure)
            .putFloat("${p}exp", config.exposurePercent)
            .putFloat("${p}gain", config.gainPercent)
            .putFloat("${p}gamma", config.gammaPercent)
            .putFloat("${p}bright", config.brightnessPercent)
            .putFloat("${p}contrast", config.contrastPercent)
            .putFloat("${p}sharp", config.sharpnessPercent)
            .putBoolean("${p}awb", config.autoWhiteBalance)
            .putBoolean("${p}stretch", config.stretchEnabled)
            .putFloat("${p}mtfB", config.mtf.blackPoint)
            .putFloat("${p}mtfM", config.mtf.midtones)
            .putFloat("${p}mtfW", config.mtf.whitePoint)
            .putInt("${p}limitMode", config.limitMode.ordinal)
            .putInt("${p}frameLimit", config.frameLimit)
            .putInt("${p}secLimit", config.durationSecLimit)
            .putString(KEY_LAST_SCENE, config.scene.key)
            .apply()
    }

    fun resetPreset(scene: AstroScenePreset): ScenePresetConfig {
        val p = "${scene.key}_"
        prefs.edit().remove("${p}saved").apply()
        return defaultPreset(scene)
    }

    companion object {
        private const val PREFS_NAME = "astro_eyepiece_presets_v1"
        private const val KEY_LAST_SCENE = "last_active_scene"

        fun defaultPreset(scene: AstroScenePreset): ScenePresetConfig = when (scene) {
            AstroScenePreset.NORMAL -> ScenePresetConfig(
                scene = AstroScenePreset.NORMAL,
                useYuyvFormat = true,
                autoExposure = true,
                exposurePercent = 50f,
                gainPercent = 0f,
                gammaPercent = 50f,
                brightnessPercent = 50f,
                contrastPercent = 50f,
                sharpnessPercent = 50f,
                autoWhiteBalance = true,
                stretchEnabled = false,
                mtf = MtfStretchParams(0f, 0.5f, 1f),
                limitMode = RecordingLimitMode.UNLIMITED,
                frameLimit = 1000,
                durationSecLimit = 60
            )
            AstroScenePreset.PLANETARY -> ScenePresetConfig(
                scene = AstroScenePreset.PLANETARY,
                useYuyvFormat = true, // YUYV default for maximum UVC eyepiece compatibility
                autoExposure = false,
                exposurePercent = 18f,
                gainPercent = 15f,
                gammaPercent = 50f,
                brightnessPercent = 50f,
                contrastPercent = 55f,
                sharpnessPercent = 65f,
                autoWhiteBalance = true,
                stretchEnabled = false,
                mtf = MtfStretchParams(0f, 0.5f, 1f),
                limitMode = RecordingLimitMode.FRAMES,
                frameLimit = 1000,
                durationSecLimit = 60
            )
            AstroScenePreset.LUNAR -> ScenePresetConfig(
                scene = AstroScenePreset.LUNAR,
                useYuyvFormat = true,
                autoExposure = false,
                exposurePercent = 15f,
                gainPercent = 5f,
                gammaPercent = 50f,
                brightnessPercent = 48f,
                contrastPercent = 60f,
                sharpnessPercent = 62f,
                autoWhiteBalance = true,
                stretchEnabled = false,
                mtf = MtfStretchParams(0f, 0.5f, 1f),
                limitMode = RecordingLimitMode.SECONDS,
                frameLimit = 1000,
                durationSecLimit = 60
            )
            AstroScenePreset.DSO -> ScenePresetConfig(
                scene = AstroScenePreset.DSO,
                useYuyvFormat = true, // YUYV uncompressed for deep-sky stacking
                autoExposure = false,
                exposurePercent = 90f,
                gainPercent = 80f,
                gammaPercent = 55f,
                brightnessPercent = 52f,
                contrastPercent = 50f,
                sharpnessPercent = 35f,
                autoWhiteBalance = false,
                stretchEnabled = true,
                mtf = MtfStretchParams(blackPoint = 0.04f, midtones = 0.22f, whitePoint = 1.0f),
                limitMode = RecordingLimitMode.UNLIMITED,
                frameLimit = 300,
                durationSecLimit = 180
            )
        }
    }
}
