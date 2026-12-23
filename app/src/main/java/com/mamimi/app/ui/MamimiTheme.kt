package com.mamimi.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Vintage camera / darkroom palette. */
object MamimiPalette {
    val Charcoal = Color(0xFF12110F)
    val Panel = Color(0xFF1B1916)
    val Cream = Color(0xFFEFE3CC)
    val CreamMuted = Color(0x99EFE3CC) // 60% alpha
    val CreamDim = Color(0x8CEFE3CC)  // ~55% alpha
    val BurntOrange = Color(0xFFD9773A)
    val Sage = Color(0xFF7B8C6F)
    val Viewfinder = Color(0xFF0C0B09)
    val Hairline = Color(0x38EFE3CC)  // ~22% alpha
}

val MonoEyebrow = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 10.sp,
    letterSpacing = 1.6.sp,
    fontWeight = FontWeight.Medium,
    color = MamimiPalette.CreamMuted,
    lineHeight = 14.sp
)

val MonoLabel = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 10.sp,
    letterSpacing = 1.4.sp,
    fontWeight = FontWeight.Medium,
    color = MamimiPalette.Cream.copy(alpha = 0.78f),
    lineHeight = 14.sp
)

val MonoMeta = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 10.sp,
    letterSpacing = 1.0.sp,
    fontWeight = FontWeight.Normal,
    color = MamimiPalette.CreamMuted,
    lineHeight = 15.sp
)

val MonoTiny = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 9.sp,
    letterSpacing = 0.7.sp,
    fontWeight = FontWeight.Normal,
    color = MamimiPalette.CreamDim,
    lineHeight = 14.sp
)

@Composable
fun MamimiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = MamimiPalette.BurntOrange,
            onPrimary = MamimiPalette.Charcoal,
            secondary = MamimiPalette.Sage,
            onSecondary = MamimiPalette.Charcoal,
            background = MamimiPalette.Charcoal,
            onBackground = MamimiPalette.Cream,
            surface = MamimiPalette.Panel,
            onSurface = MamimiPalette.Cream,
            surfaceVariant = MamimiPalette.Panel,
            onSurfaceVariant = MamimiPalette.CreamMuted,
            error = MamimiPalette.BurntOrange,
            onError = MamimiPalette.Charcoal
        ),
        content = content
    )
}
