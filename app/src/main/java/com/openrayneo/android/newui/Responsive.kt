// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * How much room the window actually gives us. Chosen from width AND height, because a phone in
 * landscape is wide but has almost no vertical space — the case that used to break the glasses page.
 */
internal enum class LensForm {
    /** Portrait phone. */
    COMPACT,

    /** 600dp+ wide: tablet portrait, foldable unfolded, split screen. */
    MEDIUM,

    /** 840dp+ wide: tablet landscape, desktop window. */
    EXPANDED,

    /** Under 480dp tall: phone landscape, tiny windows. Everything gets shorter, not just narrower. */
    SHORT,
}

internal val LocalLensForm = staticCompositionLocalOf { LensForm.COMPACT }

/** True when the page should lay itself out in columns instead of one narrow stack. */
internal val LensForm.isWide: Boolean
    get() = this == LensForm.MEDIUM || this == LensForm.EXPANDED