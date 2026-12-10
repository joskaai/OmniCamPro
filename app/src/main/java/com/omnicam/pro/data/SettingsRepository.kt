package com.omnicam.pro.data

import android.content.Context
import android.content.SharedPreferences
import com.omnicam.pro.camera.CameraSettings
import com.omnicam.pro.camera.CameraMode
import com.omnicam.pro.camera.ColorSpace
import com.omnicam.pro.camera.FocusMode
import com.omnicam.pro.camera.GridType
import com.omnicam.pro.camera.MeteringMode
import com.omnicam.pro.camera.OutputFormat
import com.omnicam.pro.camera.Stabilization
import com.omnicam.pro.camera.VolumeKeyAction
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Persistencia de ajustes en SharedPreferences + StateFlow reactivo.
 * Cada cambio se guarda y se expone a la UI y al Camera2Manager.
 */
class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("omnicam_settings", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<CameraSettings> = _settings.asStateFlow()

    fun update(transform: (CameraSettings) -> CameraSettings) {
        _settings.update { transform(it).also(::save) }
    }

    private fun save(s: CameraSettings) {
        prefs.edit()
            .putString("mode", s.mode.name)
            .putString("physicalCameraId", s.physicalCameraId)
            .putFloat("zoomRatio", s.zoomRatio)
            .putLong("exposureTimeNs", s.exposureTimeNs ?: -1L)
            .putInt("iso", s.iso ?: -1)
            .putInt("maxIsoAuto", s.maxIsoAuto)
            .putFloat("ev", s.exposureCompensationEv)
            .putString("metering", s.meteringMode.name)
            .putBoolean("aebEnabled", s.aebEnabled)
            .putInt("aebShots", s.aebShots)
            .putFloat("aebStepEv", s.aebStepEv)
            .putString("focusMode", s.focusMode.name)
            .putFloat("focusDiopters", s.focusDistanceDiopters)
            .putString("stabilization", s.stabilization.name)
            .putInt("wbKelvin", s.whiteBalanceKelvin)
            .putInt("wbGM", s.wbGreenMagenta)
            .putString("outputFormat", s.outputFormat.name)
            .putInt("jpegQuality", s.jpegQuality)
            .putString("colorSpace", s.colorSpace.name)
            .putInt("sharpness", s.sharpness)
            .putInt("noiseReduction", s.noiseReduction)
            .putInt("saturation", s.saturation)
            .putInt("contrast", s.contrast)
            .putString("gridType", s.gridType.name)
            .putBoolean("maxBrightness", s.maxBrightness)
            .putString("volumeKeyAction", s.volumeKeyAction.name)
            .putInt("videoBitrateMbps", s.videoBitrateMbps)
            .putBoolean("videoLogProfile", s.videoLogProfile)
            .putInt("burstFrameCount", s.burstFrameCount)
            .putFloat("apertureF", s.apertureF)
            .putBoolean("neuralBurstEnabled", s.neuralBurstEnabled)
            .putBoolean("superResolution4K", s.superResolution4K)
            .apply()
    }

    private fun load(): CameraSettings {
        fun <T : Enum<T>> enum(key: String, values: Array<T>, def: T): T {
            val name = prefs.getString(key, def.name) ?: def.name
            return values.firstOrNull { it.name == name } ?: def
        }
        val expNs = prefs.getLong("exposureTimeNs", -1L)
        val iso = prefs.getInt("iso", -1)
        return CameraSettings(
            mode = enum("mode", CameraMode.values(), CameraMode.FOTO),
            physicalCameraId = prefs.getString("physicalCameraId", null),
            zoomRatio = prefs.getFloat("zoomRatio", 1f),
            exposureTimeNs = if (expNs < 0) null else expNs,
            iso = if (iso < 0) null else iso,
            maxIsoAuto = prefs.getInt("maxIsoAuto", 6400),
            exposureCompensationEv = prefs.getFloat("ev", 0f),
            meteringMode = enum("metering", MeteringMode.values(), MeteringMode.MATRIX),
            aebEnabled = prefs.getBoolean("aebEnabled", false),
            aebShots = prefs.getInt("aebShots", 3),
            aebStepEv = prefs.getFloat("aebStepEv", 1f),
            focusMode = enum("focusMode", FocusMode.values(), FocusMode.CAF),
            focusDistanceDiopters = prefs.getFloat("focusDiopters", 0f),
            stabilization = enum("stabilization", Stabilization.values(), Stabilization.HYBRID),
            whiteBalanceKelvin = prefs.getInt("wbKelvin", 5500),
            wbGreenMagenta = prefs.getInt("wbGM", 0),
            outputFormat = enum("outputFormat", OutputFormat.values(), OutputFormat.JPEG),
            jpegQuality = prefs.getInt("jpegQuality", 95),
            colorSpace = enum("colorSpace", ColorSpace.values(), ColorSpace.SRGB),
            sharpness = prefs.getInt("sharpness", 50),
            noiseReduction = prefs.getInt("noiseReduction", 50),
            saturation = prefs.getInt("saturation", 50),
            contrast = prefs.getInt("contrast", 50),
            gridType = enum("gridType", GridType.values(), GridType.THIRDS),
            maxBrightness = prefs.getBoolean("maxBrightness", true),
            volumeKeyAction = enum("volumeKeyAction", VolumeKeyAction.values(), VolumeKeyAction.SHUTTER),
            videoBitrateMbps = prefs.getInt("videoBitrateMbps", 100),
            videoLogProfile = prefs.getBoolean("videoLogProfile", false),
            burstFrameCount = prefs.getInt("burstFrameCount", 16),
            apertureF = prefs.getFloat("apertureF", 1.8f),
            neuralBurstEnabled = prefs.getBoolean("neuralBurstEnabled", true),
            superResolution4K = prefs.getBoolean("superResolution4K", true)
        )
    }
}
