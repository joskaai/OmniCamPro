package com.omnicam.pro.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Tema oscuro AMOLED de alto contraste (negro puro). */
private val AmoledScheme = darkColorScheme(
    primary = Color(0xFF00E5FF),
    onPrimary = Color.Black,
    secondary = Color(0xFFFFC107),
    background = Color.Black,
    surface = Color(0xFF0A0A0A),
    onBackground = Color.White,
    onSurface = Color.White,
    error = Color(0xFFFF5252)
)

@Composable
fun OmniCamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = AmoledScheme, content = content)
}
