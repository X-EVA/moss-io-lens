// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The iO product shot, one still image.
 *
 * There used to be a live Filament stage and a baked WebP clip here. Both were removed on
 * purpose: the glb read as a cheap toy next to the real product, and the live version kept a
 * render loop running for a picture the user looks at for two seconds. A still costs nothing,
 * decodes instantly, and cannot look wrong.
 *
 * [pose] is kept in the signature because callers already know the link state; a still cannot
 * show it, so it is ignored rather than silently mis-drawn.
 */
@Composable
internal fun GlassesArtwork(
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") pose: GlassesPose = GlassesPose.Resting,
    @Suppress("UNUSED_PARAMETER") enable3d: Boolean = false,
) {
    ProductShot(modifier)
}

/**
 * The official product render, framed as a white tile.
 *
 * The source is a 1200x539 studio shot on a white sweep. Dropping it straight onto the dark
 * card left a hard white rectangle, so it gets rounded corners and a little inset: it now reads
 * as a deliberate photo tile instead of a misplaced asset.
 */
@Composable
internal fun ProductShot(
    modifier: Modifier = Modifier,
    tileHeight: Dp = 158.dp,
    // The shot is on a white studio sweep. Behind it sits a tile that has to belong to the page it
    // is on: a cool grey tile under a warm palette reads as a pasted screenshot.
    tileColor: Color = Color(0xFFEFF2F6),
    // The shot is a studio sweep: pure white is correct on paper, and a searchlight in a dark room.
    // The caller passes a dim veil there instead of the app shipping two different photos.
    overlay: Color? = null,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .fillMaxWidth(0.96f)
                .height(tileHeight)
                .clip(RoundedCornerShape(16.dp))
                .background(tileColor),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.rayneo_io_hero),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            if (overlay != null) {
                Box(Modifier.fillMaxSize().background(overlay))
            }
        }
    }
}

/** Coarse link state for the artwork area and the header line. */
internal enum class GlassesPose { Resting, Connecting, Connected }

internal fun LinkPhase.glassesPose(): GlassesPose = when (this) {
    LinkPhase.FULL -> GlassesPose.Connected
    LinkPhase.SCANNING, LinkPhase.CONNECTING, LinkPhase.RETRY_WAIT -> GlassesPose.Connecting
    else -> GlassesPose.Resting
}