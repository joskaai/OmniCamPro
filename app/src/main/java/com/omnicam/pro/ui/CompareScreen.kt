package com.omnicam.pro.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.omnicam.pro.camera.BurstResult

/**
 * Comparador Antes (fotograma base sin procesar) vs Después (resultado
 * Neural Burst 4K) con métricas reales del motor nativo.
 */
@Composable
fun CompareScreen(result: BurstResult, onClose: () -> Unit) {
    var split by remember { mutableStateOf(0.5f) }

    val before = remember(result.baseFramePath) {
        runCatching { BitmapFactory.decodeFile(result.baseFramePath) }.getOrNull()
    }
    val after = remember(result.outputPath) {
        runCatching { BitmapFactory.decodeFile(result.outputPath) }.getOrNull()
    }

    Column(
        modifier = Modifier.fillMaxSize().background(Color.Black).padding(16.dp)
    ) {
        Text("Neural Burst — Antes / Después", color = Color.White,
            style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))

        Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .background(Color(0xFF111111))) {
            after?.let {
                Image(bitmap = it.asImageBitmap(), contentDescription = "Después",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            }
            before?.let {
                val bmp = it.asImageBitmap()
                Canvas(
                    modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                        detectHorizontalDragGestures { change, _ ->
                            split = (change.position.x / size.width).coerceIn(0.05f, 0.95f)
                        }
                    }
                ) {
                    // Recorte izquierdo = "antes"
                    val clipW = size.width * split
                    drawImage(
                        image = bmp,
                        srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
                        srcSize = androidx.compose.ui.unit.IntSize(bmp.width, bmp.height),
                        dstOffset = androidx.compose.ui.unit.IntOffset.Zero,
                        dstSize = androidx.compose.ui.unit.IntSize(clipW.toInt(), size.height.toInt())
                    )
                    drawLine(Color(0xFF00E5FF), Offset(clipW, 0f),
                        Offset(clipW, size.height), strokeWidth = 3f)
                }
            }
            Text("ANTES", color = Color.White, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp))
            Text("DESPUÉS", color = Color(0xFF00E5FF),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp))
        }

        Spacer(Modifier.height(16.dp))
        MetricRow("Tiempo total", "${result.processingMs} ms")
        MetricRow("Fotogramas fusionados", "${result.framesFused}")
        MetricRow("Delegado NPU", result.delegateUsed)
        MetricRow("CPU", "${result.cpuMs} ms")
        MetricRow("GPU (Vulkan)", "${result.gpuMs} ms")
        MetricRow("NPU", "${result.npuMs} ms")
        MetricRow("Resolución", "${result.width} × ${result.height}")
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onClose,
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF00E5FF), contentColor = Color.Black),
            modifier = Modifier.align(Alignment.End)
        ) { Text("Cerrar") }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Color(0xFF9E9E9E), style = MaterialTheme.typography.bodyMedium)
        Text(value, color = Color.White, style = MaterialTheme.typography.bodyMedium)
    }
}
