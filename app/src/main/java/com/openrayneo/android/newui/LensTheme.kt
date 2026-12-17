// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Lens UI theme — cold dark palette, tuned for OLED power saving.
 * Near-black neutral grey base (OLED pixels off) + small-area cyan-blue accents.
 * Avoids large blue fills: blue subpixels are the least power-efficient on OLED.
 */
object LensColors {
    val Base = Color(0xFF080B0F)        // near-black, cold tint
    val Surface = Color(0xFF10151B)     // card surface
    val SurfaceAlt = Color(0xFF161C24)  // raised surface
    val Border = Color(0xFF25303A)
    val Text = Color(0xFFE6EDF3)
    val TextMuted = Color(0xFF8B9AA8)
    val TextFaint = Color(0xFF5A6875)
    val Accent = Color(0xFF4DD0E1)      // cyan — small area only
    val AccentDim = Color(0xFF1B7C8C)
    val Success = Color(0xFF5FD0A0)
    val Warning = Color(0xFFE0B060)
    val Danger = Color(0xFFE07070)
    val LensGreen = Color(0xFF5EFFA3)   // matches the glasses' own display green
}

@Composable
fun LensTheme(content: @Composable () -> Unit) {
    val scheme = darkColorScheme(
        primary = LensColors.Accent,
        onPrimary = LensColors.Base,
        primaryContainer = LensColors.AccentDim,
        onPrimaryContainer = LensColors.Text,
        secondary = LensColors.TextMuted,
        onSecondary = LensColors.Base,
        background = LensColors.Base,
        onBackground = LensColors.Text,
        surface = LensColors.Surface,
        onSurface = LensColors.Text,
        surfaceVariant = LensColors.SurfaceAlt,
        onSurfaceVariant = LensColors.TextMuted,
        outline = LensColors.Border,
        error = LensColors.Danger,
        onError = LensColors.Base,
    )
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(6.dp),
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(18.dp),
        extraLarge = RoundedCornerShape(24.dp),
    )
    val base = Typography()
    val typography = Typography(
        headlineLarge = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Medium, color = LensColors.Text),
        headlineMedium = TextStyle(fontSize = 21.sp, fontWeight = FontWeight.Medium, color = LensColors.Text),
        titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Medium, color = LensColors.Text),
        titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium, color = LensColors.Text),
        bodyLarge = TextStyle(fontSize = 15.sp, color = LensColors.Text),
        bodyMedium = TextStyle(fontSize = 13.sp, color = LensColors.Text),
        bodySmall = TextStyle(fontSize = 12.sp, color = LensColors.TextMuted),
        labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, color = LensColors.Text),
        labelMedium = TextStyle(fontSize = 12.sp, color = LensColors.TextMuted),
        labelSmall = TextStyle(fontSize = 11.sp, color = LensColors.TextFaint),
    )
    MaterialTheme(colorScheme = scheme, shapes = shapes, typography = typography, content = content)
}
