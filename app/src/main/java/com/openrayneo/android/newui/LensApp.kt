// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * New app shell: four pages (Assistant / Glasses / Memory / Settings) + a custom cold-dark dock
 * + a global talk overlay. Adapts to the window: bottom dock on phones, left rail on wide or
 * short-landscape windows, and the page column never stretches past a readable width.
 */
internal enum class LensTab { ASSISTANT, GLASSES, MODULES, SETTINGS }

@Composable
internal fun LensApp(
    assistant: @Composable (onOpenMemory: () -> Unit) -> Unit,
    glasses: @Composable () -> Unit,
    modules: @Composable (onOpenMemory: () -> Unit) -> Unit,
    memory: @Composable (onBack: () -> Unit) -> Unit,
    settings: @Composable () -> Unit,
    talkOverlay: (@Composable (onClose: () -> Unit) -> Unit)? = null,
    startTab: LensTab = LensTab.GLASSES,
) {
    var tab by remember { mutableStateOf(startTab) }
    var showTalk by remember { mutableStateOf(false) }
    // 记忆详情做成全屏浮层而不是第四个 tab 的下级页面：助手页底部的记忆条要能一步打开它，
    // 走「模块 → 记忆归档」会多一次点击，而"回看刚才说了什么"是高频动作。
    var memoryOpen by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().background(LensColors.Base)) {
        if (memoryOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(
                        WindowInsets.safeDrawing.only(
                            WindowInsetsSides.Top + WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                        )
                    )
            ) { memory { memoryOpen = false } }
        } else {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val form = when {
                // Height first: a landscape phone satisfies every width rule and still has no room.
                maxHeight < 480.dp -> LensForm.SHORT
                maxWidth >= 840.dp -> LensForm.EXPANDED
                maxWidth >= 600.dp -> LensForm.MEDIUM
                else -> LensForm.COMPACT
            }

            CompositionLocalProvider(LocalLensForm provides form) {
                val page: @Composable () -> Unit = {
                    when (tab) {
                        LensTab.ASSISTANT -> assistant { memoryOpen = true }
                        LensTab.GLASSES -> glasses()
                        LensTab.MODULES -> modules { memoryOpen = true }
                        LensTab.SETTINGS -> settings()
                    }
                }

                if (form.isWide || form == LensForm.SHORT) {
                    // Rail keeps full height for content; a bottom dock would eat the only axis
                    // a landscape phone has left.
                    Row(
                        Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            )
                            .imePadding(),
                    ) {
                        LensRail(
                            selected = tab,
                            compact = form == LensForm.SHORT,
                            onSelect = { tab = it },
                            onTalk = { showTalk = true },
                        )
                        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.fillMaxSize().widthIn(max = if (form == LensForm.EXPANDED) 900.dp else 720.dp)) {
                                page()
                            }
                        }
                    }
                } else {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            )
                            // Edge-to-edge swallows adjustResize, so the keyboard has to be handled
                            // here or the composer sits under it.
                            .imePadding(),
                    ) {
                        Box(Modifier.fillMaxSize().weight(1f)) { page() }
                        LensDock(selected = tab, onSelect = { tab = it }, onTalk = { showTalk = true })
                    }
                }

                if (showTalk && talkOverlay != null) {
                    talkOverlay { showTalk = false }
                }
            }
        }
        }
    }
}

@Composable
private fun LensDock(selected: LensTab, onSelect: (LensTab) -> Unit, onTalk: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .background(LensColors.Surface)
            .navigationBarsPadding()
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        DockItem(Icons.Outlined.Headset, "助手", selected == LensTab.ASSISTANT) { onSelect(LensTab.ASSISTANT) }
        DockItem(Icons.Outlined.Visibility, "眼镜", selected == LensTab.GLASSES) { onSelect(LensTab.GLASSES) }
        // Center talk button — small-area cyan accent.
        Box(
            Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(LensColors.Accent)
                .clickable(onClick = onTalk),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Mic, "语音", tint = LensColors.Base)
        }
        DockItem(Icons.Outlined.Apps, "模块", selected == LensTab.MODULES) { onSelect(LensTab.MODULES) }
        DockItem(Icons.Outlined.Settings, "设置", selected == LensTab.SETTINGS) { onSelect(LensTab.SETTINGS) }
    }
}

@Composable
private fun RowScope.DockItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    Column(
        Modifier
            .weight(1f)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, label, tint = if (selected) LensColors.Accent else LensColors.TextFaint)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(
                color = if (selected) LensColors.Accent else LensColors.TextFaint,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

/** Left rail for wide windows and landscape phones. */
@Composable
private fun LensRail(
    selected: LensTab,
    compact: Boolean,
    onSelect: (LensTab) -> Unit,
    onTalk: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxHeight()
            .width(if (compact) 78.dp else 92.dp)
            .background(LensColors.Surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .padding(vertical = if (compact) 6.dp else 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp),
    ) {
        RailItem(Icons.Outlined.Headset, "助手", selected == LensTab.ASSISTANT, compact) { onSelect(LensTab.ASSISTANT) }
        RailItem(Icons.Outlined.Visibility, "眼镜", selected == LensTab.GLASSES, compact) { onSelect(LensTab.GLASSES) }
        RailItem(Icons.Outlined.Apps, "模块", selected == LensTab.MODULES, compact) { onSelect(LensTab.MODULES) }
        RailItem(Icons.Outlined.Settings, "设置", selected == LensTab.SETTINGS, compact) { onSelect(LensTab.SETTINGS) }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier
                .size(if (compact) 44.dp else 52.dp)
                .clip(CircleShape)
                .background(LensColors.Accent)
                .clickable(onClick = onTalk),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Mic, "语音", tint = LensColors.Base)
        }
    }
}

@Composable
private fun RailItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = if (compact) 5.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(icon, label, tint = if (selected) LensColors.Accent else LensColors.TextFaint)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(
                color = if (selected) LensColors.Accent else LensColors.TextFaint,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}