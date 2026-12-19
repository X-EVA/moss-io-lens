// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrayneo.android.newui.LensColors

/** How the app answers the system appearance setting: "system", "light" or "dark". */
@Composable
fun isMonetDark(appearance: String): Boolean = when (appearance) {
    "light" -> false
    "dark" -> true
    else -> isSystemInDarkTheme()
}

/**
 * Wraps the app in Material3 with the Monet tokens.
 *
 * Two side effects matter:
 *  - [LensColors] is kept alive as a *view* onto the active palette, so the screens that have not
 *    been rebuilt yet stop rendering cold near-black the moment the theme flips. Nothing in the old
 *    pages has to change for that to hold, and the mapping disappears screen by screen as each one
 *    is rewritten.
 */
@Composable
fun MonetTheme(appearance: String = "system", content: @Composable () -> Unit) {
    val dark = isMonetDark(appearance)
    val p = remember(dark) { monetPalette(dark) }

    val scheme = if (dark) {
        darkColorScheme(
            primary = p.primary,
            onPrimary = p.onPrimary,
            primaryContainer = p.primarySoft,
            onPrimaryContainer = p.ink,
            secondary = p.mist,
            onSecondary = p.ground,
            tertiary = p.dawn,
            onTertiary = p.onPrimary,
            background = p.ground,
            onBackground = p.ink,
            surface = p.card,
            onSurface = p.ink,
            surfaceVariant = p.cardRaised,
            onSurfaceVariant = p.inkSoft,
            outline = p.hairline,
            outlineVariant = p.hairline,
            error = p.danger,
            onError = p.onPrimary,
        )
    } else {
        lightColorScheme(
            primary = p.primary,
            onPrimary = p.onPrimary,
            primaryContainer = p.primarySoft,
            onPrimaryContainer = p.ink,
            secondary = p.mist,
            onSecondary = p.onPrimary,
            tertiary = p.dawn,
            onTertiary = p.onPrimary,
            background = p.ground,
            onBackground = p.ink,
            surface = p.card,
            onSurface = p.ink,
            surfaceVariant = p.cardRaised,
            onSurfaceVariant = p.inkSoft,
            outline = p.hairline,
            outlineVariant = p.hairline,
            error = p.danger,
            onError = p.onPrimary,
        )
    }

    val shapes = Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(22.dp),
        extraLarge = RoundedCornerShape(28.dp),
    )

    // Colours are intentionally absent here: every Text takes its colour from the palette at the
    // call site, except the defaults below which would otherwise come from Material's purple.
    val typography = Typography(
        headlineLarge = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.2).sp),
        headlineMedium = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, letterSpacing = (-0.1).sp),
        titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Medium),
        titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium),
        bodyLarge = TextStyle(fontSize = 15.sp),
        bodyMedium = TextStyle(fontSize = 13.sp),
        bodySmall = TextStyle(fontSize = 12.sp),
        labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
        labelMedium = TextStyle(fontSize = 12.sp),
        labelSmall = TextStyle(fontSize = 11.sp),
    )

    SideEffect { LensColors.adopt(p) }

    CompositionLocalProvider(LocalMonet provides p) {
        MaterialTheme(colorScheme = scheme, shapes = shapes, typography = typography, content = content)
    }
}