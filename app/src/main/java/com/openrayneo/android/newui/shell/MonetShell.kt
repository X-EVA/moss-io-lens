// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openrayneo.android.newui.LensForm
import com.openrayneo.android.newui.LocalLensForm
import com.openrayneo.android.newui.isWide
import com.openrayneo.android.newui.kit.GlowBackdrop
import com.openrayneo.android.newui.theme.LocalMonet

/**
 * Four places, not five. 模块 stopped being a tab: a tab that only forwards to a grid costs a tap and
 * teaches nothing. It lives as a grid on the glasses page (and as「更多模块」under the assistant), so
 * 记忆 can be a destination in its own right.
 */
internal enum class MonetTab { ASSISTANT, GLASSES, MEMORY, SETTINGS }

/**
 * Shell: warm ground, a dock that floats above it (never a bar welded to the edge), and a page column
 * that refuses to stretch past a readable width on tablets and unfolded screens.
 */
@Composable
internal fun MonetApp(
    assistant: @Composable (openMemory: () -> Unit) -> Unit,
    glasses: @Composable () -> Unit,
    memory: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    talkOverlay: (@Composable (onClose: () -> Unit) -> Unit)? = null,
    startTab: MonetTab = MonetTab.GLASSES,
    /** 外部托管当前 Tab：整屏浮层（模块/设备设置/工具）返回时不能让壳层状态被销毁而跳回眼镜页。 */
    tabControl: MutableState<MonetTab>? = null,
) {
    val fallbackTab = remember { mutableStateOf(startTab) }
    val tabHolder = tabControl ?: fallbackTab
    val tab = tabHolder.value
    var showTalk by remember { mutableStateOf(false) }
    val p = LocalMonet.current

    GlowBackdrop {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val form = when {
                // Height first: landscape phones pass every width test and still have no room.
                maxHeight < 480.dp -> LensForm.SHORT
                maxWidth >= 840.dp -> LensForm.EXPANDED
                maxWidth >= 600.dp -> LensForm.MEDIUM
                else -> LensForm.COMPACT
            }

            CompositionLocalProvider(LocalLensForm provides form) {
                val page: @Composable () -> Unit = {
                    when (tab) {
                        MonetTab.ASSISTANT -> assistant { tabHolder.value = MonetTab.MEMORY }
                        MonetTab.GLASSES -> glasses()
                        MonetTab.MEMORY -> memory()
                        MonetTab.SETTINGS -> settings()
                    }
                }

                if (form.isWide || form == LensForm.SHORT) {
                    Row(
                        Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            )
                            .imePadding(),
                    ) {
                        MonetRail(tab, compact = form == LensForm.SHORT, onSelect = { tabHolder.value = it }, onTalk = { showTalk = true })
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
                            .imePadding(),
                    ) {
                        Box(Modifier.fillMaxWidth().weight(1f)) { page() }
                        Box(Modifier.fillMaxWidth().background(p.ground).padding(bottom = 10.dp)) {
                            MonetDock(tab, onSelect = { tabHolder.value = it }, onTalk = { showTalk = true })
                        }
                    }
                }

                if (showTalk && talkOverlay != null) talkOverlay { showTalk = false }
            }
        }
    }
}

@Composable
private fun MonetDock(selected: MonetTab, onSelect: (MonetTab) -> Unit, onTalk: () -> Unit) {
    val p = LocalMonet.current
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp)
            .heightIn(min = 64.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(p.card)
            .navigationBarsPadding()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        DockItem(Icons.Outlined.AutoAwesome, "助手", selected == MonetTab.ASSISTANT) { onSelect(MonetTab.ASSISTANT) }
        DockItem(Icons.Outlined.Visibility, "眼镜", selected == MonetTab.GLASSES) { onSelect(MonetTab.GLASSES) }
        TalkButton(size = 54.dp, onClick = onTalk)
        DockItem(Icons.Outlined.History, "记忆", selected == MonetTab.MEMORY) { onSelect(MonetTab.MEMORY) }
        DockItem(Icons.Outlined.Settings, "设置", selected == MonetTab.SETTINGS) { onSelect(MonetTab.SETTINGS) }
    }
}

@Composable
private fun RowScope.DockItem(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val p = LocalMonet.current
    Column(
        Modifier
            .weight(1f)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, label, tint = if (selected) p.primary else p.inkFaint)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            color = if (selected) p.primary else p.inkFaint,
        )
    }
}

/** The mic is the one large filled thing on the screen: a warm gradient, no ring, no pulse. */
@Composable
private fun TalkButton(size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val p = LocalMonet.current
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(p.primary, p.dawn)))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Outlined.Mic, "语音", tint = p.onPrimary, modifier = Modifier.size(size * 0.42f))
    }
}

@Composable
private fun MonetRail(selected: MonetTab, compact: Boolean, onSelect: (MonetTab) -> Unit, onTalk: () -> Unit) {
    val p = LocalMonet.current
    Column(
        Modifier
            .fillMaxHeight()
            .width(if (compact) 76.dp else 88.dp)
            .background(p.ground)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .padding(vertical = if (compact) 6.dp else 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 6.dp),
    ) {
        RailItem(Icons.Outlined.AutoAwesome, "助手", selected == MonetTab.ASSISTANT, compact) { onSelect(MonetTab.ASSISTANT) }
        RailItem(Icons.Outlined.Visibility, "眼镜", selected == MonetTab.GLASSES, compact) { onSelect(MonetTab.GLASSES) }
        RailItem(Icons.Outlined.History, "记忆", selected == MonetTab.MEMORY, compact) { onSelect(MonetTab.MEMORY) }
        RailItem(Icons.Outlined.Settings, "设置", selected == MonetTab.SETTINGS, compact) { onSelect(MonetTab.SETTINGS) }
        Spacer(Modifier.weight(1f))
        TalkButton(size = if (compact) 44.dp else 52.dp, onClick = onTalk)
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
    val p = LocalMonet.current
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(vertical = if (compact) 5.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(icon, label, tint = if (selected) p.primary else p.inkFaint)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
            color = if (selected) p.primary else p.inkFaint,
        )
    }
}