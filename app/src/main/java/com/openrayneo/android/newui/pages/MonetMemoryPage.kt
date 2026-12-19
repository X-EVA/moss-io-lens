// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.openrayneo.android.AppModel
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SoftCard
import com.openrayneo.android.newui.theme.LocalMonet

/**
 * 记忆页：两个库（长期记忆 / 对话记录）分开数、分开看。
 *
 * 对话记录按小时打包。一个下午说了四十句，摊成四十行只会让人放弃翻；打成一个包、默认只露第一条，
 * 想细看再展开——这才是"回看刚才说了什么"的实际用法。
 */
@Composable
internal fun MonetMemoryPage(model: AppModel) {
    val p = LocalMonet.current
    val records = model.state.conversation.records
    val notes = model.brainNotes
    var openHour by remember { mutableStateOf(setOf<Long>()) }
    val hourBuckets = remember(records) {
        records.take(120).groupBy { it.createdAt / 3_600_000L }.toList().sortedByDescending { it.first }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 10.dp)) {
                Text("记忆", style = MaterialTheme.typography.headlineLarge, color = p.ink)
                Text(
                    when {
                        notes.isEmpty() && records.isEmpty() -> "还没有存下任何记忆"
                        notes.isEmpty() -> "${records.size} 段对话记录 · 还没让我记住事"
                        else -> "${notes.size} 条长期记忆 · ${records.size} 段对话记录"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
            }
        }

        item {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(p.primarySoft)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Storage, null, tint = p.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text("本地加密存储", style = MaterialTheme.typography.labelMedium, color = p.ink, modifier = Modifier.weight(1f))
                Text("仅此设备", style = MaterialTheme.typography.labelSmall, color = p.inkSoft)
            }
        }

        item {
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Psychology, null, tint = p.primary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("长期记忆", style = MaterialTheme.typography.titleMedium, color = p.ink)
                        Text(
                            when {
                                notes.isEmpty() -> "还没有让我记住的事"
                                notes.size > 6 -> "${notes.size} 条 · 只列最近 6 条"
                                else -> "${notes.size} 条 · 说「记住…」就会存这里"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkSoft,
                        )
                    }
                    if (notes.isNotEmpty()) {
                        QuietPill("清空", onClick = { model.clearBrainNotes() })
                    }
                }
                notes.takeLast(6).forEach { note ->
                    Text(
                        "· $note",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.inkSoft,
                        modifier = Modifier.padding(start = 30.dp, top = 6.dp),
                    )
                }
            }
        }

        item {
            Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 18.dp, bottom = 6.dp)) {
                Text("最近记录", style = MaterialTheme.typography.titleMedium, color = p.ink)
                Text(
                    if (records.isEmpty()) "说完的话会按小时打包出现在这里" else "按小时打包，默认只露第一条",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                )
            }
        }

        if (records.isEmpty()) {
            item {
                SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), padding = 14.dp) {
                    Text("暂无记录", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                }
            }
        } else {
            items(hourBuckets.size) { index ->
                val (hour, group) = hourBuckets[index]
                val expanded = hour in openHour
                SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(hourLabel(hour * 3_600_000L), style = MaterialTheme.typography.titleMedium, color = p.ink)
                            Text(
                                "${group.size} 段对话 · ${group.sumOf { it.derived.size }} 条回答",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.inkSoft,
                            )
                        }
                        QuietPill(if (expanded) "收起" else "展开", onClick = {
                            openHour = if (expanded) openHour - hour else openHour + hour
                        })
                    }
                    val shown = if (expanded) group else group.take(1)
                    for (rec in shown) {
                        val head = rec.segments.firstOrNull()?.text?.trim()?.replace("\n", " ")
                        Text(
                            "· " + head?.take(20)?.takeIf { it.isNotBlank() }
                                ?.let { if (head.length > 20) "$it…" else it }
                                .orEmpty().ifBlank { rec.title },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (expanded) p.ink else p.inkSoft,
                            modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                        )
                        Text(
                            "  ${clockLabel(rec.createdAt)} · ${rec.segments.size} 段 · ${rec.derived.size} 条回答",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.inkFaint,
                            modifier = Modifier.padding(start = 10.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun hourLabel(at: Long): String =
    java.text.SimpleDateFormat("yyyy年M月d日 H时", java.util.Locale.CHINA).format(java.util.Date(at))

private fun clockLabel(at: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))