// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.pages

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.openrayneo.android.AppModel
import com.openrayneo.android.AnswerSource
import com.openrayneo.android.local.toolbox.ToolShortcuts
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SoftCard
import com.openrayneo.android.newui.theme.LocalMonet

/**
 * 助手页：一句问候、三个能直接点的起手式、对话流、记忆条、输入条。
 *
 * 起手式只往输入框里填字，不直接发送——用户要先看见自己问的是什么，再决定发不发。
 * 空会话时不放"暂无内容"这种否定式占位，而是给三个真能用的话头。
 */
@Composable
internal fun MonetAssistantPage(
    model: AppModel,
    onOpenMemory: () -> Unit = {},
    onOpenModules: () -> Unit = {},
    onOpenTool: (String) -> Unit = {},
) {
    val p = LocalMonet.current
    val s = model.state
    val backend = model.config.optString("mobileAgentBackend", "local").trim().lowercase()
    val local = backend.isBlank() || backend == "local"
    val modelName = model.config.optString("modelName").ifBlank { "未配置模型" }
    val configured = if (local) model.mobileModelConfigured else s.agentServer.enabled
    val history = remember(model.phoneHistory, model.voiceHistory, model.historyEpoch) {
        (model.voiceHistory + model.phoneHistory).filter { it.at >= model.historyEpoch }.sortedBy { it.at }
    }
    val hasCurrent = s.phoneQuestion.isNotBlank() || s.phoneAnswer.isNotBlank() || s.phoneRunning
    val listState = rememberLazyListState()
    val itemCount = history.size + (if (hasCurrent) 1 else 0)

    LaunchedEffect(Unit) { model.refreshNow(); model.warmBrain() }
    LaunchedEffect(itemCount, s.phoneAnswer) { if (itemCount > 0) listState.scrollToItem(itemCount - 1) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 22.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("助手", style = MaterialTheme.typography.headlineLarge, color = p.ink)
                Text(
                    "${if (local) "本地 Agent" else "DSH Go"} · $modelName" +
                        if (local && s.brainModel.isNotBlank() && s.brainModel != modelName)
                            " → ${s.brainModel.substringAfterLast('/')}"
                        else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.primary,
                )
            }
            QuietPill(
                "新对话",
                enabled = !s.phoneRunning,
                onClick = { model.newConversation(AnswerSource.MOBILE_AGENT) },
            )
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (itemCount == 0) {
                item {
                    WelcomeBlock(onPick = { text -> model.phoneDraft = text }, onOpenModules = onOpenModules)
                }
            }
            items(history) { turn -> MonetTurn(question = turn.question, answer = turn.answer) }
            if (hasCurrent) {
                item(key = "current") {
                    MonetTurn(
                        question = s.phoneQuestion,
                        answer = s.phoneAnswer,
                        status = s.phoneStatus,
                        running = s.phoneRunning,
                    )
                }
            }
        }

        // 自制工具台前两行（规划 v1.2 §8）：台前只认磁盘。
        // 内置模板在首次进入时落盘，之后与用户自建工具走同一条读路径（不再有硬编码列表）。
        val context = LocalContext.current
        val prefs = remember { com.openrayneo.android.local.toolbox.ToolPrefs(context) }
        var prefsVersion by remember { mutableStateOf(0) }
        var showAllTools by remember { mutableStateOf(false) }
        val allTiles = remember(prefsVersion) {
            runCatching { com.openrayneo.android.local.toolbox.ToolboxCatalog.ensureBuiltins(context, prefs) }
            com.openrayneo.android.local.toolbox.ToolboxCatalog.list(context)
                .map { ToolTileData(id = it.id, name = it.name, glyph = it.glyph) }
        }
        val prefMap = remember(prefsVersion, allTiles) { allTiles.associateWith { prefs.pref(it.id) }.mapKeys { it.key.id } }
        val visible = allTiles.filterNot { prefMap[it.id]?.removed == true }
        val topIds = remember(prefsVersion, visible) {
            com.openrayneo.android.local.toolbox.ToolStripOrder.topNDynamic(
                visible.map { it.id }, prefMap, 5,
            )
        }
        val topTiles = topIds.mapNotNull { id -> visible.firstOrNull { it.id == id } }
            .map { it.copy(pinned = prefMap[it.id]?.pinnedInAssistant == true) }

        fun refreshPrefs() { prefsVersion++ }
        fun openTool(id: String) {
            prefs.markUsed(id); refreshPrefs()
            // 打开真实工具首屏（ToolScreen），不在台前直接触发动作。
            onOpenTool(id)
        }

        ToolStripGrid(
            tools = topTiles,
            totalCount = visible.size,
            onOpenTool = { openTool(it) },
            onOpenAll = { showAllTools = true },
            onCreate = { model.phoneDraft = "帮我做个工具：" },
        )

        if (showAllTools) {
            AllToolsSheet(
                tools = visible,
                prefs = prefMap,
                onDismiss = { showAllTools = false },
                onOpenTool = { openTool(it) },
                onTogglePin = { id ->
                    val cur = prefs.pref(id).pinnedInAssistant
                    prefs.setPinned(id, !cur); refreshPrefs()
                },
                onToggleDisable = { id ->
                    val cur = prefs.pref(id).disabled
                    prefs.setDisabled(id, !cur); refreshPrefs()
                },
                onRemove = { id -> prefs.setRemoved(id, true); refreshPrefs() },
                onAddToHome = { tool ->
                    if (!ToolShortcuts.isSupported(context)) {
                        Toast.makeText(context, "这个桌面不支持快捷方式", Toast.LENGTH_SHORT).show()
                    } else if (ToolShortcuts.isPinned(context, tool.id)) {
                        Toast.makeText(context, "已经在桌面上了，要换图标先删桌面上那个", Toast.LENGTH_SHORT).show()
                    } else if (ToolShortcuts.pin(context, tool.id, tool.name, tool.glyph)) {
                        Toast.makeText(context, "已发起，去桌面点「添加」", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, "钉不上去，可能被系统限制了", Toast.LENGTH_SHORT).show()
                    }
                },
                onManage = { showAllTools = false; onOpenModules() }, // 二级管理页复用模块页入口，避免范围膨胀
            )
        }

        MemoryStrip(model, onOpenMemory)

        Composer(
            draft = model.phoneDraft,
            running = s.phoneRunning,
            error = model.error,
            hint = when {
                !configured && local -> "先在「设置」里填写模型地址与 API Key"
                !configured -> "DSH Go 未启用，可在「设置」切到本地 Agent"
                else -> null
            },
            onDraft = { model.phoneDraft = it },
            onSend = {
                if (model.phoneDraft.isNotBlank() && !s.phoneRunning) {
                    model.error = null
                    model.send(AnswerSource.MOBILE_AGENT)
                }
            },
            onStop = { model.attempt { model.service().cancelAnswer(AnswerSource.MOBILE_AGENT) } },
        )
    }

    val pending = s.pendingTool
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { model.resolveTool(pending.id, false) },
            title = { Text("允许执行这个操作？", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(pending.name, color = p.primary, style = MaterialTheme.typography.bodyMedium)
                    Text(pending.detail, style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
                }
            },
            confirmButton = {
                TextButton(onClick = { model.resolveTool(pending.id, true) }) { Text("允许", color = p.primary) }
            },
            dismissButton = {
                TextButton(onClick = { model.resolveTool(pending.id, false) }) { Text("拒绝", color = p.inkSoft) }
            },
            containerColor = p.card,
        )
    }
}

/** 空会话的起手式。三句都是"填进去"，不是"替你发"。 */
@Composable
private fun WelcomeBlock(onPick: (String) -> Unit, onOpenModules: () -> Unit) {
    val p = LocalMonet.current
    val openers = listOf(
        "帮我把刚才那段话整理成三条要点",
        "今天还剩哪些事，按时间排一下",
        "这句话翻成英文并解释语气",
    )
    Column(Modifier.fillMaxWidth().padding(top = 36.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Outlined.AutoAwesome, null, tint = p.primary, modifier = Modifier.size(28.dp))
        Text("说一句，我记下来", style = MaterialTheme.typography.headlineMedium, color = p.ink)
        Text(
            "语音走眼镜麦克风，文字在这里输入。说过的话会自动进记忆，随时能翻。",
            style = MaterialTheme.typography.bodySmall,
            color = p.inkSoft,
        )
        Spacer(Modifier.height(10.dp))
        openers.forEach { text ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(p.card)
                    .border(1.dp, p.hairline, RoundedCornerShape(18.dp))
                    .clickable { onPick(text) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text, style = MaterialTheme.typography.bodyMedium, color = p.ink, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Outlined.Send, null, tint = p.inkFaint, modifier = Modifier.size(16.dp))
            }
        }
        // 长尾入口：宫格只放 8 格，剩下的全在这里，助手页也给一条，不必先跑去眼镜页。
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            QuietPill("更多模块", onClick = onOpenModules)
            Spacer(Modifier.width(10.dp))
            Text(
                "天气 / 音乐 / 通知 / 记忆归档",
                style = MaterialTheme.typography.labelSmall,
                color = p.inkFaint,
            )
        }
    }
}

@Composable
private fun MonetTurn(question: String, answer: String, status: String = "", running: Boolean = false) {
    val p = LocalMonet.current
    val showAnswer = answer.isNotBlank() || running || (question.isNotBlank() && status.isNotBlank())
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (question.isNotBlank()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Text(
                    question,
                    modifier = Modifier
                        .widthIn(max = 300.dp)
                        .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(p.primarySoft)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = p.ink,
                )
            }
        }
        if (showAnswer) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Column(
                    Modifier
                        .widthIn(max = 320.dp)
                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(p.card)
                        .border(1.dp, p.hairline, RoundedCornerShape(topStart = 6.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    when {
                        answer.isNotBlank() -> {
                            Text(answer, style = MaterialTheme.typography.bodyMedium, color = p.ink)
                            if (running && status.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(status, style = MaterialTheme.typography.labelSmall, color = p.inkFaint)
                            }
                        }
                        running -> Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = p.primary)
                            Text(status.ifBlank { "思考中…" }, style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
                        }
                        else -> Text(status.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall, color = p.warn)
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryStrip(model: AppModel, onOpenMemory: () -> Unit) {
    val p = LocalMonet.current
    val records = model.state.conversation.records
    val start = remember {
        java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
    val todayCount = remember(records, start) { records.count { it.createdAt >= start } }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(p.cardRaised)
            .clickable(onClick = onOpenMemory)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Storage, null, tint = p.primary, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("记忆", style = MaterialTheme.typography.labelMedium, color = p.ink)
            Text(
                if (records.isEmpty() && model.brainNotes.isEmpty()) "还没有存下任何记忆"
                else "今天 $todayCount 段 · ${model.brainNotes.size} 条长期记忆",
                style = MaterialTheme.typography.labelSmall,
                color = p.inkFaint,
            )
        }
        Text("查看", style = MaterialTheme.typography.labelMedium, color = p.primary)
    }
}

/** 输入条：地面色 + 一根发丝线，不做整条白底——白底会把对话流截成两段。 */
@Composable
private fun Composer(
    draft: String,
    running: Boolean,
    error: String?,
    hint: String?,
    onDraft: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val p = LocalMonet.current
    Column(
        Modifier
            .fillMaxWidth()
            .background(p.ground)
            .border(1.dp, p.hairline, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
            .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 8.dp),
    ) {
        if (!error.isNullOrBlank()) {
            Text(error, style = MaterialTheme.typography.labelSmall, color = p.danger, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        }
        if (hint != null) {
            Text(hint, style = MaterialTheme.typography.labelSmall, color = p.warn, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(100.dp))
                    .border(1.dp, p.hairline, RoundedCornerShape(100.dp)),
                placeholder = { Text("问助手…", color = p.inkFaint, style = MaterialTheme.typography.bodyMedium) },
                maxLines = 4,
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = p.card,
                    unfocusedContainerColor = p.card,
                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    focusedTextColor = p.ink,
                    unfocusedTextColor = p.ink,
                    cursorColor = p.primary,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
            )
            Box(
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(
                        if (running) Brush.linearGradient(listOf(p.cardRaised, p.cardRaised))
                        else Brush.linearGradient(listOf(p.primary, p.dawn))
                    )
                    .clickable { if (running) onStop() else onSend() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (running) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.Send,
                    if (running) "停止当前回答" else "发送",
                    tint = if (running) p.danger else p.onPrimary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}