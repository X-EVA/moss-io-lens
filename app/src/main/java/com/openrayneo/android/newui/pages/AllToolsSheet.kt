package com.openrayneo.android.newui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AddToHomeScreen
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openrayneo.android.local.TimerService
import com.openrayneo.android.local.toolbox.ToolPref
import com.openrayneo.android.newui.theme.LocalMonet
import com.openrayneo.android.newui.theme.MonetPalette

/**
 * 「我的工具」就地菜单（规划 v1.2 §8 / M2 第 3 项）。
 *
 * 顶部：全局"进行中计时"卡（只读看进度，来自 TimerService.snapshots）。
 * 分区：常用（已置顶）/ 其他，每行可打开、可长按弹上下文操作（置顶/停用/移除）。
 * 与二级管理页分离：这里是"打开+轻管理"，批量排序/删除在管理页。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AllToolsSheet(
    tools: List<ToolTileData>,
    prefs: Map<String, ToolPref>,
    onDismiss: () -> Unit,
    onOpenTool: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onToggleDisable: (String) -> Unit,
    onRemove: (String) -> Unit,
    onAddToHome: (ToolTileData) -> Unit,
    onManage: () -> Unit,
) {
    val p = LocalMonet.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.cardRaised,
        dragHandle = { BottomSheetDefaults.DragHandle(color = p.hairline) },
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("我的工具 · 自制", style = MaterialTheme.typography.titleMedium, color = p.ink, modifier = Modifier.weight(1f))
                Icon(Icons.Outlined.Close, "关闭", tint = p.inkFaint, modifier = Modifier.size(20.dp).clickable(onClick = onDismiss))
            }
            Spacer(Modifier.height(4.dp))
            Text("你用一句话做的工具", style = MaterialTheme.typography.bodySmall, color = p.inkSoft)

            Spacer(Modifier.height(12.dp))
            GlobalTimerCard(p)

            val pinned = tools.filter { prefs[it.id]?.pinnedInAssistant == true }
            val others = tools.filter { prefs[it.id]?.pinnedInAssistant != true }
            if (pinned.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("常用（已置顶 ${pinned.size}）", style = MaterialTheme.typography.labelMedium, color = p.primary)
                ToolRows(pinned, prefs, p, onOpenTool, onTogglePin, onToggleDisable, onRemove, onAddToHome)
            }
            if (others.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("其他（${others.size}）", style = MaterialTheme.typography.labelMedium, color = p.inkSoft)
                ToolRows(others, prefs, p, onOpenTool, onTogglePin, onToggleDisable, onRemove, onAddToHome)
            }

            Spacer(Modifier.height(14.dp))
            Box(
                Modifier.fillMaxWidth().height(48.dp)
                    .clip(RoundedCornerShape(14.dp)).background(p.card)
                    .clickable(onClick = onManage)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text("管理全部（置顶排序 / 停用 / 移除）›", style = MaterialTheme.typography.bodyMedium, color = p.primary)
            }
        }
    }
}

@Composable
private fun GlobalTimerCard(p: MonetPalette) {
    val snapshots by TimerService.snapshots.collectAsState()
    val active = snapshots.filter { it.status == TimerService.Status.RUNNING || it.status == TimerService.Status.PAUSED }
    if (active.isEmpty()) return
    val running = active.filter { it.status == TimerService.Status.RUNNING }
    val head = running.firstOrNull() ?: active.first()
    val secs = (head.remainingMs / 1000).coerceAtLeast(0)
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.card)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Column {
            Text("进行中计时", style = MaterialTheme.typography.labelMedium, color = p.inkSoft)
            Spacer(Modifier.height(4.dp))
            Text(
                if (head.status == TimerService.Status.PAUSED) "${head.label} · 已暂停"
                else "${head.label} · 剩余 ${secs}s" + if (running.size > 1) "（另 ${running.size - 1} 个）" else "",
                style = MaterialTheme.typography.bodyMedium, color = p.dawn,
            )
        }
    }
}

@Composable
private fun ToolRows(
    rows: List<ToolTileData>,
    prefs: Map<String, ToolPref>,
    p: MonetPalette,
    onOpen: (String) -> Unit,
    onPin: (String) -> Unit,
    onDisable: (String) -> Unit,
    onRemove: (String) -> Unit,
    onAddToHome: (ToolTileData) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        rows.forEach { tool ->
            val pref = prefs[tool.id]
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(p.card)
                    .clickable { onOpen(tool.id) } // M2：点击即打开（内置模板演示）
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tool.glyph, style = MaterialTheme.typography.titleMedium, color = p.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(tool.name, style = MaterialTheme.typography.bodyMedium, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val status = when {
                            pref?.disabled == true -> "已停用"
                            pref?.pinnedInAssistant == true -> "已置顶 · 台前"
                            else -> "在「全部」里"
                        }
                        Text(status, style = MaterialTheme.typography.labelSmall, color = p.inkFaint)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Outlined.AddToHomeScreen, "钉桌面", tint = p.dawn,
                            modifier = Modifier.size(20.dp).clickable { onAddToHome(tool) })
                        Icon(Icons.Outlined.PushPin, "置顶", tint = if (pref?.pinnedInAssistant == true) p.primary else p.inkFaint,
                            modifier = Modifier.size(20.dp).clickable { onPin(tool.id) })
                        Icon(Icons.Outlined.Block, if (pref?.disabled == true) "启用" else "停用", tint = p.inkFaint,
                            modifier = Modifier.size(20.dp).clickable { onDisable(tool.id) })
                        Icon(Icons.Outlined.DeleteOutline, "移除", tint = p.danger,
                            modifier = Modifier.size(20.dp).clickable { onRemove(tool.id) })
                    }
                }
            }
        }
    }
}
