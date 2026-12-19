// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.kit

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.openrayneo.android.newui.theme.LocalMonet

/**
 * The base layer every Monet screen sits on: warm paper with a faint haze that is a little warmer at
 * the top and a little cooler at the bottom. It is a single brush, not a gradient stack — the point
 * is that the eye never notices it.
 */
@Composable
fun GlowBackdrop(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val p = LocalMonet.current
    Box(
        modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(p.hazeTop, p.ground, p.hazeBottom))),
        content = content,
    )
}

/**
 * The only card shape in the app: warm surface, one hairline, no shadow. Separation comes from the
 * line, not from elevation, because elevation on a warm ground reads as grime.
 */
@Composable
fun SoftCard(
    modifier: Modifier = Modifier,
    padding: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    raised: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val p = LocalMonet.current
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier
            .clip(shape)
            .background(if (raised) p.cardRaised else p.card)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    ) {
        Surface(
            color = Color.Transparent,
            shape = shape,
            border = BorderStroke(1.dp, p.hairline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(padding), content = content)
        }
    }
}

enum class PillTone { Idle, Live, Warn, Danger, Accent }

/** Status pill: dot + word, small and quiet. Never more than one per header. */
@Composable
fun StatusPill(text: String, tone: PillTone = PillTone.Idle, modifier: Modifier = Modifier) {
    val p = LocalMonet.current
    val tint = when (tone) {
        PillTone.Idle -> p.inkFaint
        PillTone.Live -> p.ok
        PillTone.Warn -> p.warn
        PillTone.Danger -> p.danger
        PillTone.Accent -> p.primary
    }
    Row(
        modifier
            .clip(RoundedCornerShape(100.dp))
            .background(tint.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(tint))
        Text(text, style = androidx.compose.material3.MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable
fun SectionHeader(title: String, sub: String? = null, modifier: Modifier = Modifier) {
    val p = LocalMonet.current
    Column(modifier.padding(start = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = androidx.compose.material3.MaterialTheme.typography.titleMedium, color = p.ink)
        if (sub != null) {
            Text(sub, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = p.inkFaint)
        }
    }
}

/**
 * 二级页统一的顶栏：左边一颗返回圆钮，中间标题 + 一行副标题，右边留一个动作槽。
 *
 * 之前三个二级页各写一套「← 返回 + 居中标题 + 右侧文字动作」，字号和边距都不一样，
 * 从设置页点进去像换了个 App。这里收成一处。
 */
@Composable
fun SubPageHeader(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    action: @Composable (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val p = LocalMonet.current
    Row(
        modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(p.cardRaised)
                .clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Text("‹", style = androidx.compose.material3.MaterialTheme.typography.titleLarge, color = p.ink)
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                title,
                style = androidx.compose.material3.MaterialTheme.typography.headlineSmall,
                color = p.ink,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                )
            }
        }
        action?.invoke()
    }
}

/** Label on the left, value on the right, hairline between rows handled by the caller. */
@Composable
fun InfoRow(label: String, value: String, valueTint: Color? = null, modifier: Modifier = Modifier) {
    val p = LocalMonet.current
    Row(modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium, color = p.inkSoft, modifier = Modifier.weight(1f))
        Text(
            value,
            style = androidx.compose.material3.MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = valueTint ?: p.ink,
        )
    }
}

/** Filled pill button for the single primary action of a screen. */
@Composable
fun PrimaryPill(text: String, onClick: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier) {
    val p = LocalMonet.current
    Box(
        modifier
            .clip(RoundedCornerShape(100.dp))
            .background(if (enabled) p.primary else p.hairline)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = androidx.compose.material3.MaterialTheme.typography.labelLarge,
            color = if (enabled) p.onPrimary else p.inkFaint,
        )
    }
}

/** Quiet outlined pill for secondary actions; never two of them side by side. */
@Composable
fun QuietPill(text: String, onClick: () -> Unit, enabled: Boolean = true, modifier: Modifier = Modifier) {
    val p = LocalMonet.current
    Box(
        modifier
            .clip(RoundedCornerShape(100.dp))
            .background(p.cardRaised)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = androidx.compose.material3.MaterialTheme.typography.labelMedium,
            color = if (enabled) p.ink else p.inkFaint,
        )
    }
}