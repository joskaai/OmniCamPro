package com.omnicam.pro.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import com.omnicam.pro.camera.LiveMetrics

/**
 * Histograma RGB + Luminancia en vivo (64 bins) con marcadores de cebra
 * al 95 % y 100 % de sobreexposición.
 */
@Composable
fun HistogramView(metrics: LiveMetrics, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().height(72.dp)) {
            HistogramChannel(metrics.histogramR, Color(0xFFFF5252), Modifier.weight(1f))
            HistogramChannel(metrics.histogramG, Color(0xFF69F0AE), Modifier.weight(1f))
            HistogramChannel(metrics.histogramB, Color(0xFF40C4FF), Modifier.weight(1f))
            HistogramChannel(metrics.histogramLuma, Color.White, Modifier.weight(1f))
        }
        // Indicadores de cebra: 95 % (amarillo) y 100 % (rojo)
        Row(modifier = Modifier.fillMaxWidth()) {
            if (metrics.overexposed95) {
                androidx.compose.material3.Text(
                    "⚠ 95%", color = Color.Yellow,
                    style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                )
            }
            if (metrics.overexposed100) {
                androidx.compose.material3.Text(
                    "  ⚠ 100%", color = Color.Red,
                    style = androidx.compose.material3.MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
private fun HistogramChannel(data: IntArray, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.height(72.dp)) {
        val max = (data.maxOrNull() ?: 1).coerceAtLeast(1)
        val path = Path().apply {
            moveTo(0f, size.height)
            data.forEachIndexed { i, v ->
                val x = i.toFloat() / (data.size - 1) * size.width
                val y = size.height - (v.toFloat() / max) * size.height
                lineTo(x, y)
            }
            lineTo(size.width, size.height)
            close()
        }
        drawPath(path, color.copy(alpha = 0.55f))
    }
}
