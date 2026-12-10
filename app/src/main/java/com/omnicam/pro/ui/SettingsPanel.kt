package com.omnicam.pro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.omnicam.pro.camera.CameraSettings
import com.omnicam.pro.camera.ColorSpace
import com.omnicam.pro.camera.FocusMode
import com.omnicam.pro.camera.GridType
import com.omnicam.pro.camera.MeteringMode
import com.omnicam.pro.camera.OutputFormat
import com.omnicam.pro.camera.SensorInfo
import com.omnicam.pro.camera.Stabilization
import com.omnicam.pro.camera.VolumeKeyAction
import kotlin.math.roundToInt

private enum class SettingsTab(val label: String) {
    SENSOR("Sensor / Exposición"),
    ENFOQUE("Enfoque / Óptica"),
    COLOR("Color / Formato"),
    INTERFAZ("Interfaz / Hardware")
}

/**
 * Panel exhaustivo. Cada control escribe en [CameraSettings] y por tanto se
 * aplica vía `Camera2Manager.applySettings` o al pipeline nativo.
 */
@Composable
fun SettingsPanel(
    settings: CameraSettings,
    sensorInfo: SensorInfo?,
    physicalCameras: List<String>,
    onUpdate: ((CameraSettings) -> CameraSettings) -> Unit,
    onClose: () -> Unit
) {
    var tab by remember { mutableStateOf(SettingsTab.SENSOR) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xF2000000))
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Ajustes", color = Color.White,
                style = MaterialTheme.typography.headlineSmall)
            Button(
                onClick = onClose,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF00E5FF), contentColor = Color.Black)
            ) { Text("Listo") }
        }
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(SettingsTab.values().toList()) { t ->
                Box(
                    modifier = Modifier
                        .clickable { tab = t }
                        .background(if (tab == t) Color(0xFF1E1E1E) else Color.Transparent)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(t.label, color = if (tab == t) Color(0xFF00E5FF) else Color.White,
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            when (tab) {
                SettingsTab.SENSOR -> SensorTab(settings, sensorInfo, onUpdate)
                SettingsTab.ENFOQUE -> FocusTab(settings, physicalCameras, onUpdate)
                SettingsTab.COLOR -> ColorTab(settings, onUpdate)
                SettingsTab.INTERFAZ -> InterfaceTab(settings, onUpdate)
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun SensorTab(
    s: CameraSettings,
    info: SensorInfo?,
    onUpdate: ((CameraSettings) -> CameraSettings) -> Unit
) {
    val minExp = info?.minExposureNs ?: 100_000L
    val maxExp = info?.maxExposureNs ?: 33_000_000L
    SliderRow(
        title = "Obturación manual",
        valueLabel = s.exposureTimeNs?.let { formatExposure(it) } ?: "Auto",
        value = s.exposureTimeNs?.toFloat() ?: 0f,
        range = 0f..1f,
        steps = 0,
        onChange = { t ->
            // Escala logarítmica entre min y max de exposición del sensor.
            if (t == 0f) {
                onUpdate { it.copy(exposureTimeNs = null) }
            } else {
                val ns = (minExp * Math.pow(
                    (maxExp.toDouble() / minExp), (1.0 - t).toDouble()
                )).toLong()
                onUpdate { it.copy(exposureTimeNs = ns) }
            }
        }
    )
    SliderRow(
        title = "ISO manual",
        valueLabel = s.iso?.toString() ?: "Auto",
        value = s.iso?.toFloat() ?: 0f,
        range = 0f..(info?.maxIso?.toFloat() ?: 6400f),
        steps = 0,
        onChange = { v ->
            onUpdate { it.copy(iso = if (v < 1f) null else v.roundToInt()) }
        }
    )
    SliderRow(
        title = "Límite ISO en Auto",
        valueLabel = s.maxIsoAuto.toString(),
        value = s.maxIsoAuto.toFloat(),
        range = 100f..(info?.maxIso?.toFloat() ?: 12800f),
        steps = 0,
        onChange = { v -> onUpdate { it.copy(maxIsoAuto = v.roundToInt()) } }
    )
    SliderRow(
        title = "Compensación EV",
        valueLabel = "%+.1f".format(s.exposureCompensationEv),
        value = s.exposureCompensationEv,
        range = -4f..4f,
        steps = 79,
        onChange = { v -> onUpdate { it.copy(exposureCompensationEv = (v * 10).roundToInt() / 10f) } }
    )
    EnumRow("Medición", MeteringMode.values().toList(), s.meteringMode) { m ->
        onUpdate { it.copy(meteringMode = m) }
    }
    ToggleRow("Horquillado AEB", s.aebEnabled) { on ->
        onUpdate { it.copy(aebEnabled = on) }
    }
    if (s.aebEnabled) {
        EnumRow("Tomas AEB", listOf(3, 5, 7), s.aebShots) { n ->
            onUpdate { it.copy(aebShots = n) }
        }
        EnumRow("Paso AEB", listOf(0.5f, 1.0f, 2.0f), s.aebStepEv) { ev ->
            onUpdate { it.copy(aebStepEv = ev) }
        }
    }
    SliderRow(
        title = "Fotogramas Neural Burst",
        valueLabel = "${s.burstFrameCount}",
        value = s.burstFrameCount.toFloat(),
        range = 12f..20f,
        steps = 7,
        onChange = { v -> onUpdate { it.copy(burstFrameCount = v.roundToInt()) } }
    )
    ToggleRow("Neural Burst Engine", s.neuralBurstEnabled) { on ->
        onUpdate { it.copy(neuralBurstEnabled = on) }
    }
    ToggleRow("Super-Resolución 4K UHD (NPU)", s.superResolution4K) { on ->
        onUpdate { it.copy(superResolution4K = on) }
    }
}

@Composable
private fun FocusTab(
    s: CameraSettings,
    physicalCameras: List<String>,
    onUpdate: ((CameraSettings) -> CameraSettings) -> Unit
) {
    EnumRow("Modo AF", FocusMode.values().toList(), s.focusMode) { m ->
        onUpdate { it.copy(focusMode = m) }
    }
    SliderRow(
        title = "Enfoque manual",
        valueLabel = "%.2f dpt".format(s.focusDistanceDiopters),
        value = s.focusDistanceDiopters,
        range = 0f..10f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(focusMode = FocusMode.MANUAL, focusDistanceDiopters = v) } }
    )
    if (physicalCameras.isNotEmpty()) {
        EnumRow("Lente física", physicalCameras, s.physicalCameraId ?: physicalCameras.first()) { id ->
            onUpdate { it.copy(physicalCameraId = id) }
        }
    }
    EnumRow("Estabilización", Stabilization.values().toList(), s.stabilization) { st ->
        onUpdate { it.copy(stabilization = st) }
    }
    SliderRow(
        title = "Zoom",
        valueLabel = "%.1fx".format(s.zoomRatio),
        value = s.zoomRatio,
        range = 1f..30f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(zoomRatio = v) } }
    )
    SliderRow(
        title = "Apertura simulada (Retrato)",
        valueLabel = "f/%.2f".format(s.apertureF),
        value = s.apertureF,
        range = 0.95f..16f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(apertureF = v) } }
    )
    InfoText(
        if (s.zoomRatio > 5f)
            "Super-Zoom activo: MFSR con micro-movimiento (hand-shake) >5x."
        else "Zoom digital estándar; MFSR se activa automáticamente al pasar de 5x."
    )
}

@Composable
private fun ColorTab(
    s: CameraSettings,
    onUpdate: ((CameraSettings) -> CameraSettings) -> Unit
) {
    SliderRow(
        title = "Balance de blancos",
        valueLabel = "${s.whiteBalanceKelvin}K",
        value = s.whiteBalanceKelvin.toFloat(),
        range = 2000f..10000f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(whiteBalanceKelvin = v.roundToInt()) } }
    )
    SliderRow(
        title = "Tinte G/M",
        valueLabel = "${s.wbGreenMagenta}",
        value = s.wbGreenMagenta.toFloat(),
        range = -50f..50f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(wbGreenMagenta = v.roundToInt()) } }
    )
    EnumRow("Formato", OutputFormat.values().toList(), s.outputFormat) { f ->
        onUpdate { it.copy(outputFormat = f) }
    }
    SliderRow(
        title = "Calidad JPEG",
        valueLabel = "${s.jpegQuality}",
        value = s.jpegQuality.toFloat(),
        range = 85f..100f,
        steps = 14,
        onChange = { v -> onUpdate { it.copy(jpegQuality = v.roundToInt()) } }
    )
    EnumRow("Espacio de color", ColorSpace.values().toList(), s.colorSpace) { c ->
        onUpdate { it.copy(colorSpace = c) }
    }
    SliderRow("Nitidez (Edge)", "${s.sharpness}", s.sharpness.toFloat(), 0f..100f, 99) {
        v -> onUpdate { it.copy(sharpness = v.roundToInt()) }
    }
    SliderRow("Reducción de ruido ISP", "${s.noiseReduction}",
        s.noiseReduction.toFloat(), 0f..100f, 99) { v ->
        onUpdate { it.copy(noiseReduction = v.roundToInt()) }
    }
    SliderRow("Saturación", "${s.saturation}", s.saturation.toFloat(), 0f..100f, 99) { v ->
        onUpdate { it.copy(saturation = v.roundToInt()) }
    }
    SliderRow("Contraste / Curva de tonos", "${s.contrast}",
        s.contrast.toFloat(), 0f..100f, 99) { v ->
        onUpdate { it.copy(contrast = v.roundToInt()) }
    }
}

@Composable
private fun InterfaceTab(
    s: CameraSettings,
    onUpdate: ((CameraSettings) -> CameraSettings) -> Unit
) {
    EnumRow("Cuadrícula", GridType.values().toList(), s.gridType) { g ->
        onUpdate { it.copy(gridType = g) }
    }
    ToggleRow("Brillo máximo al abrir visor", s.maxBrightness) { on ->
        onUpdate { it.copy(maxBrightness = on) }
    }
    EnumRow("Botones de volumen", VolumeKeyAction.values().toList(), s.volumeKeyAction) { a ->
        onUpdate { it.copy(volumeKeyAction = a) }
    }
    SliderRow(
        title = "Bitrate de video",
        valueLabel = "${s.videoBitrateMbps} Mbps",
        value = s.videoBitrateMbps.toFloat(),
        range = 10f..150f,
        steps = 0,
        onChange = { v -> onUpdate { it.copy(videoBitrateMbps = v.roundToInt()) } }
    )
    ToggleRow("Perfil Log (Video Pro)", s.videoLogProfile) { on ->
        onUpdate { it.copy(videoLogProfile = on) }
    }
}

// --- Componentes reutilizables -------------------------------------------

@Composable
private fun SliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, color = Color(0xFFBDBDBD), style = MaterialTheme.typography.bodyMedium)
            Text(valueLabel, color = Color(0xFF00E5FF), style = MaterialTheme.typography.bodyMedium)
        }
        Slider(value = value.coerceIn(range), onValueChange = onChange,
            valueRange = range, steps = steps)
    }
}

@Composable
private fun <T> EnumRow(title: String, options: List<T>, selected: T, onSelect: (T) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, color = Color(0xFFBDBDBD), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(options) { option ->
                val isSel = option == selected
                Box(
                    modifier = Modifier
                        .clickable { onSelect(option) }
                        .background(if (isSel) Color(0xFF00E5FF) else Color(0xFF1A1A1A))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        option.toString(),
                        color = if (isSel) Color.Black else Color.White,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color(0xFFBDBDBD), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun InfoText(text: String) {
    Text(text, color = Color(0xFFFFC107), style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.padding(vertical = 6.dp))
}
