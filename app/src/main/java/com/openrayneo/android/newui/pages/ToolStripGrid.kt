package com.openrayneo.android.newui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.openrayneo.android.newui.theme.LocalMonet
import com.openrayneo.android.newui.theme.MonetPalette
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openrayneo.android.local.TimerService

/**
 * 助手页「两行常用工具」台前卡（规划 v1.2 §8）。
 *
 * 2×3=6 格：5 常用 + 1「全部」。位于对话流与 MemoryStrip 之间、固定不随对话滚动。
 * 常用位由 ToolPrefs（DataStore 索引）维护：手动置顶优先、使用频率补位；
 * 新工具默认进台前末位；台前满不自动挤掉，交给「全部」菜单里的置顶动作。
 *
 * 本版是 M1 骨架：台前内容来自内置模板（pomodoro / water-tracker），
 * 置顶偏好见 ToolPrefs；计时角标订阅 TimerService.observeByOwner 实时刷新。
 */
@Composable
internal fun ToolStripGrid(
    tools: List<ToolTileData>,
    totalCount: Int,
    onOpenTool: (String) -> Unit,
    onOpenAll: () -> Unit,
    onCreate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalMonet.current
    if (tools.isEmpty()) {
        // 空态：压成一行引导卡，把高度还给对话流
        Row(
            modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(p.cardRaised)
                .border(1.dp, p.hairline, RoundedCornerShape(16.dp))
                .clickable(onClick = onCreate)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Add, null, tint = p.primary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("还没有自己的工具", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                Text("说一句「做个喝水提醒」，或从模板起步", style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
            }
        }
        return
    }

    Column(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(p.cardRaised)
            .border(1.dp, p.hairline, RoundedCornerShape(16.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 两行，每行 3 格：前 5 格为常用工具，第 6 格固定「全部」
        val cells = (tools.take(5) + listOf<ToolTileData?>(null)).chunked(3)
        cells.forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { tile ->
                    Box(Modifier.weight(1f)) {
                        if (tile == null) {
                            AllToolsTile(totalCount = totalCount, onClick = onOpenAll, p = p)
                        } else {
                            ToolTile(tile = tile, onClick = { onOpenTool(tile.id) }, p = p)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolTile(tile: ToolTileData, onClick: () -> Unit, p: MonetPalette) {
    // 计时角标：订阅平台 TimerService 的 owner 镜像（live），聚合规则见下方 badge()
    val ownerFlow = remember(tile.id) { TimerService.observeByOwner(tile.id) }
    val snapshots by ownerFlow.collectAsState()
    val badge = timerBadge(snapshots)
    Box(
        Modifier.fillMaxWidth().height(64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(p.card)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(tile.glyph, style = MaterialTheme.typography.titleMedium, color = p.primary)
            Text(
                tile.name,
                style = MaterialTheme.typography.labelMedium,
                color = p.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 置顶角标
        if (tile.pinned) {
            Icon(
                Icons.Outlined.PushPin, "已置顶", tint = p.warn,
                modifier = Modifier.size(12.dp).align(Alignment.TopEnd),
            )
        }
        // 计时状态角标（running 剩余秒 / paused 已暂停 / completed 已完成）
        if (badge != null) {
            Text(
                badge,
                style = MaterialTheme.typography.labelSmall,
                color = p.dawn,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }
    }
}

@Composable
private fun AllToolsTile(totalCount: Int, onClick: () -> Unit, p: MonetPalette) {
    Box(
        Modifier.fillMaxWidth().height(64.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(p.card)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Icon(Icons.Outlined.Apps, null, tint = p.mist, modifier = Modifier.size(20.dp))
            Text("全部 $totalCount", style = MaterialTheme.typography.labelMedium, color = p.ink)
        }
    }
}

/** 台前工具卡数据（来自 ToolPrefs + 内置模板）。 */
data class ToolTileData(
    val id: String,
    val name: String,
    val glyph: String,
    val pinned: Boolean = false,
)

/** 计时角标聚合：running > paused > completed，同级取 remainingMs 最小者，防 UI 闪烁。 */
private fun timerBadge(snapshots: List<TimerService.TimerSnapshot>): String? {
    if (snapshots.isEmpty()) return null
    val rank = mapOf(
        TimerService.Status.RUNNING to 0,
        TimerService.Status.PAUSED to 1,
        TimerService.Status.COMPLETED to 2,
        TimerService.Status.CANCELLED to 3,
    )
    val best = snapshots.minWithOrNull(
        compareBy<TimerService.TimerSnapshot> { rank[it.status] ?: 9 }.thenBy { it.remainingMs }
    ) ?: return null
    return when (best.status) {
        TimerService.Status.RUNNING -> "${(best.remainingMs / 1000).coerceAtLeast(0)}s"
        TimerService.Status.PAUSED -> "已暂停"
        TimerService.Status.COMPLETED -> "已完成"
        TimerService.Status.CANCELLED -> null
    }
}
