package com.omnicam.pro.ui

import android.view.KeyEvent
import android.view.TextureView
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.omnicam.pro.camera.BurstResult
import com.omnicam.pro.camera.Camera2Manager
import com.omnicam.pro.camera.CameraMode
import com.omnicam.pro.camera.GridType
import com.omnicam.pro.camera.VolumeKeyAction
import com.omnicam.pro.data.SettingsRepository
import kotlinx.coroutines.launch

/**
 * Pantalla principal: visor Camera2 en vivo, superposición de cuadrícula,
 * cebras, barra de modos, disparador, panel de ajustes y comparador.
 */
@Composable
fun ViewfinderScreen(
    cameraManager: Camera2Manager,
    settingsRepo: SettingsRepository,
    nativeAvailable: Boolean
) {
    val settings by settingsRepo.settings.collectAsState()
    val metrics by cameraManager.metrics.collectAsState()
    val physicalCameras by cameraManager.physicalCameras.collectAsState()
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current

    var showSettings by remember { mutableStateOf(false) }
    var burstResult by remember { mutableStateOf<BurstResult?>(null) }
    var isProcessing by remember { mutableStateOf(false) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    val isRecording by cameraManager.isRecording.collectAsState()

    // Super-Zoom: al superar 5x se activa automáticamente el modo MFSR.
    LaunchedEffect(settings.zoomRatio) {
        if (settings.zoomRatio > 5f && settings.mode != CameraMode.SUPER_ZOOM &&
            settings.mode != CameraMode.PRO && settings.mode != CameraMode.VIDEO_PRO
        ) {
            settingsRepo.update { it.copy(mode = CameraMode.SUPER_ZOOM) }
        }
    }

    fun shoot() {
        if (isProcessing) return
        scope.launch {
            when (settings.mode) {
                CameraMode.NOCHE, CameraMode.SUPER_ZOOM, CameraMode.FOTO, CameraMode.RETRATO -> {
                    isProcessing = true
                    burstResult = cameraManager.captureBurst(settings)
                    isProcessing = false
                }
                else -> cameraManager.captureAeb(settings)
            }
        }
    }

    // Brillo máximo de pantalla mientras el visor está abierto.
    DisposableEffect(settings.maxBrightness) {
        val activity = context as? android.app.Activity
        val window = activity?.window
        val original = window?.attributes?.screenBrightness ?: -1f
        if (settings.maxBrightness && window != null) {
            val lp = window.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
            window.attributes = lp
        }
        onDispose {
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = original
                window.attributes = lp
            }
        }
    }

    // Mapeo de botones de volumen.
    DisposableEffect(settings) {
        KeyEventBus.handler = { keyCode ->
            val isVolume = keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
            if (!isVolume) false else {
                when (settings.volumeKeyAction) {
                    VolumeKeyAction.SHUTTER -> { shoot(); true }
                    VolumeKeyAction.ZOOM -> {
                        val delta = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 0.5f else -0.5f
                        settingsRepo.update {
                            it.copy(zoomRatio = (it.zoomRatio + delta).coerceIn(1f, 30f))
                        }
                        true
                    }
                    VolumeKeyAction.FOCUS -> {
                        settingsRepo.update {
                            it.copy(focusDistanceDiopters = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                                (it.focusDistanceDiopters + 0.2f).coerceIn(0f, 10f)
                            else (it.focusDistanceDiopters - 0.2f).coerceIn(0f, 10f))
                        }
                        true
                    }
                }
            }
        }
        onDispose { KeyEventBus.handler = null }
    }

    DisposableEffect(Unit) {
        onDispose { cameraManager.close() }
    }

    // Re-aplica los CaptureRequest al cambiar cualquier ajuste (debounce 120 ms
    // para no saturar el sensor al mover deslizadores).
    LaunchedEffect(settings) {
        kotlinx.coroutines.delay(120)
        if (cameraManager.hasSession()) cameraManager.startPreview(settings)
    }

    // Zoom por gesto de pinza (1x .. 30x), persistido tras el gesto.
    var liveZoom by remember { mutableStateOf(settings.zoomRatio) }
    LaunchedEffect(liveZoom) {
        kotlinx.coroutines.delay(150)
        settingsRepo.update { it.copy(zoomRatio = liveZoom) }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {

        // ---------- Visor Camera2 ----------
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).also { tv ->
                    tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(
                            st: android.graphics.SurfaceTexture, w: Int, h: Int
                        ) {
                            val ids = cameraManager.enumerateCameras()
                            if (ids.isNotEmpty()) {
                                val target = settingsRepo.settings.value.physicalCameraId
                                    ?: ids.first()
                                scope.launch {
                                    cameraManager.open(
                                        target, android.view.Surface(st),
                                        settingsRepo.settings.value
                                    )
                                }
                            }
                        }
                        override fun onSurfaceTextureSizeChanged(
                            st: android.graphics.SurfaceTexture, w: Int, h: Int
                        ) = Unit
                        override fun onSurfaceTextureDestroyed(
                            st: android.graphics.SurfaceTexture
                        ) = true
                        override fun onSurfaceTextureUpdated(
                            st: android.graphics.SurfaceTexture
                        ) = Unit
                    }
                }
            }
        )

        // ---------- Cuadrícula + nivel ----------
        GridOverlay(gridType = settings.gridType, modifier = Modifier.fillMaxSize())

        // ---------- Cebras en modo Pro ----------
        if (settings.mode == CameraMode.PRO) {
            ZebraOverlay(
                over95 = metrics.overexposed95,
                over100 = metrics.overexposed100,
                modifier = Modifier.fillMaxSize()
            )
        }

        // ---------- Punto de enfoque táctil ----------
        focusPoint?.let { point ->
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    color = Color(0xFFFFC107),
                    topLeft = point - Offset(36f, 36f),
                    size = androidx.compose.ui.geometry.Size(72f, 72f),
                    style = Stroke(width = 2f)
                )
                drawLine(Color(0xFFFFC107), point - Offset(48f, 0f),
                    point - Offset(20f, 0f), strokeWidth = 2f)
                drawLine(Color(0xFFFFC107), point + Offset(20f, 0f),
                    point + Offset(48f, 0f), strokeWidth = 2f)
            }
        }

        // ---------- Histograma en Pro ----------
        if (settings.mode == CameraMode.PRO) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 48.dp, start = 16.dp, end = 16.dp)
            ) {
                HistogramView(metrics)
                Text(
                    text = "ISO ${metrics.iso}  ·  ${formatExposure(metrics.exposureTimeNs)}" +
                        "  ·  FD ${"%.2f".format(metrics.focusDistance)} dpt",
                    color = Color(0xFF00E5FF),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }

        // ---------- Estado del motor ----------
        Text(
            text = if (nativeAvailable) "Neural Burst Engine: ON" else "Motor nativo no disponible",
            color = if (nativeAvailable) Color(0xFF69F0AE) else Color(0xFFFF5252),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 16.dp, end = 16.dp)
        )

        // ---------- Tocar para enfocar + pinza para zoom ----------
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        focusPoint = offset
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        liveZoom = (liveZoom * zoomChange).coerceIn(1f, 30f)
                    }
                }
        )

        // ---------- Controles inferiores ----------
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color(0xCC000000))
                .padding(12.dp)
        ) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(CameraMode.values().toList()) { mode ->
                    ModeChip(
                        mode = mode,
                        selected = settings.mode == mode,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            settingsRepo.update { it.copy(mode = mode) }
                        }
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { showSettings = true }) {
                    Text("⚙", color = Color.White,
                        style = MaterialTheme.typography.headlineMedium)
                }
                ShutterButton(
                    isProcessing = isProcessing,
                    isRecording = isRecording,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (settings.mode == CameraMode.VIDEO_PRO) {
                            scope.launch {
                                if (isRecording) {
                                    cameraManager.stopRecording()
                                } else {
                                    val dir = java.io.File(
                                        context.getExternalFilesDir(null), "OmniCam"
                                    ).apply { mkdirs() }
                                    val file = java.io.File(
                                        dir, "VID_${System.currentTimeMillis()}.mp4"
                                    )
                                    cameraManager.startRecording(settings, file)
                                }
                            }
                        } else {
                            shoot()
                        }
                    }
                )
                Text(
                    text = "%.1fx".format(liveZoom),
                    color = Color(0xFF00E5FF),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        // ---------- Panel de ajustes ----------
        AnimatedVisibility(visible = showSettings) {
            SettingsPanel(
                settings = settings,
                sensorInfo = cameraManager.sensorInfo(settings.physicalCameraId ?: "0"),
                physicalCameras = physicalCameras,
                onUpdate = { transform -> settingsRepo.update(transform) },
                onClose = {
                    showSettings = false
                    cameraManager.startPreview(settingsRepo.settings.value)
                }
            )
        }

        // ---------- Comparador Antes/Después ----------
        burstResult?.let { result ->
            CompareScreen(result = result, onClose = { burstResult = null })
        }
    }
}

@Composable
private fun ModeChip(mode: CameraMode, selected: Boolean, onClick: () -> Unit) {
    val label = when (mode) {
        CameraMode.FOTO -> "Foto"
        CameraMode.PRO -> "Pro"
        CameraMode.RETRATO -> "Retrato"
        CameraMode.NOCHE -> "Noche"
        CameraMode.SUPER_ZOOM -> "Super-Zoom"
        CameraMode.VIDEO_PRO -> "Video Pro"
    }
    Box(
        modifier = Modifier
            .clip(MaterialTheme.shapes.small)
            .background(if (selected) Color(0xFF00E5FF) else Color(0xFF1A1A1A))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(
            label,
            color = if (selected) Color.Black else Color.White,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

@Composable
private fun ShutterButton(
    isProcessing: Boolean,
    isRecording: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(MaterialTheme.shapes.extraLarge)
            .border(
                4.dp,
                when {
                    isRecording -> Color(0xFFFF5252)
                    isProcessing -> Color(0xFFFFC107)
                    else -> Color.White
                },
                MaterialTheme.shapes.extraLarge
            )
            .clickable(enabled = !isProcessing, onClick = onClick)
    ) {
        when {
            isRecording -> Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(Color(0xFFFF5252), MaterialTheme.shapes.small)
                    .align(Alignment.Center)
            )
            isProcessing -> Text("…", color = Color(0xFFFFC107),
                modifier = Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun GridOverlay(gridType: GridType, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val c = Color.White.copy(alpha = 0.35f)
        when (gridType) {
            GridType.THIRDS -> {
                for (i in 1..2) {
                    drawLine(c, Offset(size.width * i / 3f, 0f),
                        Offset(size.width * i / 3f, size.height), strokeWidth = 1f)
                    drawLine(c, Offset(0f, size.height * i / 3f),
                        Offset(size.width, size.height * i / 3f), strokeWidth = 1f)
                }
            }
            GridType.GOLDEN -> {
                val phi = 0.618f
                drawLine(c, Offset(size.width * phi, 0f),
                    Offset(size.width * phi, size.height), 1f)
                drawLine(c, Offset(0f, size.height * phi),
                    Offset(size.width, size.height * phi), 1f)
                drawLine(c, Offset(size.width * (1 - phi), 0f),
                    Offset(size.width * (1 - phi), size.height), 1f)
                drawLine(c, Offset(0f, size.height * (1 - phi)),
                    Offset(size.width, size.height * (1 - phi)), 1f)
            }
            GridType.FIBONACCI -> {
                var x = size.width * 0.618f
                var y = size.height * 0.618f
                var r = size.minDimension * 0.02f
                repeat(9) {
                    drawCircle(
                        Color.White.copy(alpha = 0.25f), radius = r,
                        center = Offset(x, y), style = Stroke(width = 1.5f)
                    )
                    x += r * 0.618f
                    y -= r * 0.382f
                    r *= 1.618f
                }
            }
            GridType.LEVEL -> {
                drawLine(Color(0xFF69F0AE), Offset(0f, size.height / 2),
                    Offset(size.width, size.height / 2), strokeWidth = 2f)
            }
            GridType.NONE -> Unit
        }
    }
}

@Composable
private fun ZebraOverlay(over95: Boolean, over100: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        if (over100) drawRect(Color.Red.copy(alpha = 0.10f))
        if (over95) {
            val step = 16f
            var y = 0f
            while (y < size.height) {
                drawLine(
                    Color.Yellow.copy(alpha = 0.22f),
                    Offset(0f, y), Offset(size.width, y + step),
                    strokeWidth = 2f
                )
                y += step * 2
            }
        }
    }
}

/** Formatea nanosegundos de exposición como 1/xxx s o x.x s. */
fun formatExposure(ns: Long): String {
    if (ns <= 0) return "auto"
    return if (ns < 1_000_000_000L) "1/${1_000_000_000L / ns}s"
    else "%.1fs".format(ns / 1_000_000_000.0)
}
