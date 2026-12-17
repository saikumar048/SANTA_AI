package com.santa.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFFA32A2A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDAD6),
    onPrimaryContainer = Color(0xFF410003),
    secondary = Color(0xFF2F6A45),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB2F1C3),
    onSecondaryContainer = Color(0xFF00210E),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFFB3AC),
    onPrimary = Color(0xFF640D12),
    primaryContainer = Color(0xFF832025),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFF96D5A8),
    onSecondary = Color(0xFF00391C),
    secondaryContainer = Color(0xFF14512F),
    onSecondaryContainer = Color(0xFFB2F1C3),
)

@Composable
fun SantaTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) Dark else Light, content = content)
}
