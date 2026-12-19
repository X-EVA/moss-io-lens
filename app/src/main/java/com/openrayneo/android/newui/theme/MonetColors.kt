// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.theme

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Monet warm-light palette ("莫奈柔光").
 *
 * The old UI was a cold near-black tuned for OLED power. That trade is gone: the app is read in
 * short bursts, and a warm paper ground reads far better in daylight while still collapsing to a
 * warm charcoal at night. Every colour below is semantic — screens must never reach for a raw hex,
 * because light/dark are two hand-tuned sets, not one set with an opacity trick.
 *
 * Rules baked into the palette:
 *  - accent is small-area only (藕粉紫); it never fills a large surface,
 *  - Dawn orange marks the single primary action on a screen,
 *  - the HUD green is the one colour that must match what the lens draws, so it is identical in
 *    both modes and never used for chrome,
 *  - hairlines carry all separation: no drop shadows, no elevation games.
 */
data class MonetPalette(
    val dark: Boolean,
    val ground: Color,
    val hazeTop: Color,
    val hazeBottom: Color,
    val card: Color,
    val cardRaised: Color,
    val hairline: Color,
    val ink: Color,
    val inkSoft: Color,
    val inkFaint: Color,
    val primary: Color,
    val onPrimary: Color,
    val primarySoft: Color,
    val dawn: Color,
    val mist: Color,
    val hud: Color,
    val ok: Color,
    val warn: Color,
    val danger: Color,
)

private val Light = MonetPalette(
    dark = false,
    ground = Color(0xFFF8F6F2),
    hazeTop = Color(0xFFFCF2E9),
    hazeBottom = Color(0xFFEFF2F1),
    card = Color(0xFFFFFDFB),
    cardRaised = Color(0xFFF3EEE8),
    hairline = Color(0xFFE6DFD5),
    ink = Color(0xFF201E1D),
    inkSoft = Color(0xFF6C635B),
    inkFaint = Color(0xFF9C928A),
    primary = Color(0xFFA87994),
    onPrimary = Color(0xFFFFF8F3),
    primarySoft = Color(0xFFF1E4EA),
    dawn = Color(0xFFD56540),
    mist = Color(0xFF7FB9BD),
    hud = Color(0xFF5EFFA3),
    ok = Color(0xFF4E9B7A),
    warn = Color(0xFFC08434),
    danger = Color(0xFFC25A54),
)

private val Dark = MonetPalette(
    dark = true,
    ground = Color(0xFF17140F),
    hazeTop = Color(0xFF241C17),
    hazeBottom = Color(0xFF141715),
    card = Color(0xFF211D18),
    cardRaised = Color(0xFF2B2620),
    hairline = Color(0xFF39322B),
    ink = Color(0xFFF4EFE9),
    inkSoft = Color(0xFFB7ACA3),
    inkFaint = Color(0xFF7F756C),
    primary = Color(0xFFC99DB6),
    onPrimary = Color(0xFF231A20),
    primarySoft = Color(0xFF35272F),
    dawn = Color(0xFFE07A55),
    mist = Color(0xFF8FCBD0),
    hud = Color(0xFF5EFFA3),
    ok = Color(0xFF6FBF95),
    warn = Color(0xFFD9A15C),
    danger = Color(0xFFDE7B74),
)

fun monetPalette(dark: Boolean): MonetPalette = if (dark) Dark else Light

val LocalMonet = staticCompositionLocalOf { Light }