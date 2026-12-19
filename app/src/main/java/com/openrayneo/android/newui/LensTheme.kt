// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openrayneo.android.newui.theme.MonetPalette
import com.openrayneo.android.newui.theme.monetPalette

/**
 * Legacy colour names, now a *view* onto the active Monet palette instead of a fixed cold-dark set.
 *
 * Screens still written against these names keep compiling and, more importantly, stop fighting the
 * theme: flip to light and they turn warm paper without a line of code changing. New screens read
 * `LocalMonet` directly; as each old screen is rewritten its use of this object disappears.
 */
object LensColors {
    // Snapshot state, not a plain var: screens that read these names compose *before* the theme's
    // side effect runs, so the first frame would otherwise paint the old cold palette and never
    // repaint. State makes the swap observable, which is the whole point of the shim.
    private val state = androidx.compose.runtime.mutableStateOf(monetPalette(dark = true))
    private val current: MonetPalette get() = state.value

    fun adopt(palette: MonetPalette) {
        state.value = palette
    }

    val Base get() = current.ground
    val Surface get() = current.card
    val SurfaceAlt get() = current.cardRaised
    val Border get() = current.hairline
    val Text get() = current.ink
    val TextMuted get() = current.inkSoft
    val TextFaint get() = current.inkFaint
    val Accent get() = current.primary
    val AccentDim get() = current.primarySoft
    val Success get() = current.ok
    val Warning get() = current.warn
    val Danger get() = current.danger
    val LensGreen get() = current.hud
}

/** Old entry point, kept so nothing breaks while the shell is migrated to [com.openrayneo.android.newui.theme.MonetTheme]. */
@Composable
fun LensTheme(content: @Composable () -> Unit) {
    val p = monetPalette(dark = true)
    SideEffect { LensColors.adopt(p) }
    val scheme = darkColorScheme(
        primary = p.primary,
        onPrimary = p.onPrimary,
        primaryContainer = p.primarySoft,
        onPrimaryContainer = p.ink,
        secondary = p.inkSoft,
        onSecondary = p.ground,
        background = p.ground,
        onBackground = p.ink,
        surface = p.card,
        onSurface = p.ink,
        surfaceVariant = p.cardRaised,
        onSurfaceVariant = p.inkSoft,
        outline = p.hairline,
        error = p.danger,
        onError = p.onPrimary,
    )
    val shapes = Shapes(
        extraSmall = RoundedCornerShape(6.dp),
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(18.dp),
        extraLarge = RoundedCornerShape(24.dp),
    )
    val typography = Typography(
        headlineLarge = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Medium),
        headlineMedium = TextStyle(fontSize = 21.sp, fontWeight = FontWeight.Medium),
        titleLarge = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.Medium),
        titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium),
        bodyLarge = TextStyle(fontSize = 15.sp),
        bodyMedium = TextStyle(fontSize = 13.sp),
        bodySmall = TextStyle(fontSize = 12.sp),
        labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium),
        labelMedium = TextStyle(fontSize = 12.sp),
        labelSmall = TextStyle(fontSize = 11.sp),
    )
    MaterialTheme(colorScheme = scheme, shapes = shapes, typography = typography, content = content)
}