// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.background
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.openrayneo.android.ToolConfirm
import com.openrayneo.android.glassesPose

/** Skeleton screens for the three tabs. Wire real state in phase 2; phase 1 = structure + visuals. */

@Composable
internal fun SectionTitle(text: String, sub: String? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp)) {
        Text(text, style = MaterialTheme.typography.titleMedium)
        sub?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = LensColors.TextFaint) }
    }
}

/**
 * 旧页面的唯一卡片原语。骨架换成莫奈之后它也跟着换：22dp 圆角、一根发丝线、零阴影。
 * 这一处改动让助手/记忆/模块/设备设置四页同时跟上，不必逐页重写。
 */
@Composable
internal fun LensCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(LensColors.Surface)
            .border(1.dp, LensColors.Border, RoundedCornerShape(22.dp))
            .padding(16.dp),
        content = content,
    )
}

@Composable
internal fun StatRow(icon: ImageVector, label: String, value: String, ok: Boolean = true) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
        Icon(icon, null, tint = if (ok) LensColors.Accent else LensColors.TextFaint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodySmall, color = if (ok) LensColors.Success else LensColors.TextMuted)
    }
}

// ---- Assistant tab -----------------------------------------------------------

@Composable
internal fun AssistantScreen(model: com.openrayneo.android.AppModel, onOpenMemory: () -> Unit = {}) {
    val s = model.state
    val backend = model.config.optString("mobileAgentBackend", "local").trim().lowercase()
    val local = backend.isBlank() || backend == "local"
    val modelName = model.config.optString("modelName").ifBlank { "未配置模型" }
    val configured = if (local) model.mobileModelConfigured else s.agentServer.enabled
    val history = remember(model.phoneHistory, model.voiceHistory, model.historyEpoch) {
        (model.voiceHistory + model.phoneHistory)
            .filter { it.at >= model.historyEpoch }
            .sortedBy { it.at }
    }
    val hasCurrent = s.phoneQuestion.isNotBlank() || s.phoneAnswer.isNotBlank() || s.phoneRunning
    val listState = rememberLazyListState()
    val itemCount = history.size + (if (hasCurrent) 1 else 0)
    // Pull fresh voice history whenever the tab appears, then keep scrolling on new content.
    LaunchedEffect(Unit) { model.refreshNow(); model.warmBrain() }
    LaunchedEffect(itemCount, s.phoneAnswer) {
        if (itemCount > 0) listState.scrollToItem(itemCount - 1)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 18.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("助手", style = MaterialTheme.typography.headlineLarge)
                Text(
                    // Show the model that is actually answering: after a fallback the configured
                    // primary may be parked, and the header is the only place that says so.
                    "${if (local) "本地 Agent" else "DSH Go"} · $modelName" +
                        if (local && s.brainModel.isNotBlank() && s.brainModel != modelName)
                            " → ${s.brainModel.substringAfterLast('/')}"
                        else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = LensColors.Accent,
                )
            }
            TextButton(
                onClick = { model.newConversation(com.openrayneo.android.AnswerSource.MOBILE_AGENT) },
                enabled = !s.phoneRunning,
            ) { Text("新对话", color = if (s.phoneRunning) LensColors.TextFaint else LensColors.Accent) }
        }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (itemCount == 0) {
                item {
                    Box(Modifier.fillMaxWidth().height(160.dp), Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Outlined.ChatBubbleOutline, null, tint = LensColors.TextFaint)
                            Spacer(Modifier.height(8.dp))
                            Text("还没有对话，直接在下方输入", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        }
                    }
                }
            }
            items(history) { turn ->
                ChatTurn(question = turn.question, answer = turn.answer)
            }
            if (hasCurrent) {
                item(key = "current") {
                    ChatTurn(
                        question = s.phoneQuestion,
                        answer = s.phoneAnswer,
                        status = s.phoneStatus,
                        running = s.phoneRunning,
                    )
                }
            }
        }

        // 记忆条：只报"今天存了几段 + 长期记了几条"，点进去才是完整归档。
        // 完整归档是长列表，塞进助手页会把对话挤没，所以这里只留一行入口。
        MemoryStrip(model, onOpenMemory)

        // Input bar
        Column(
            Modifier.fillMaxWidth().background(LensColors.Surface).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
        ) {
            val err = model.error
            if (!err.isNullOrBlank()) {
                Text(
                    err,
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.Danger,
                    modifier = Modifier.padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                )
            }
            if (!configured) {
                Text(
                    if (local) "先在「设置」里填写模型地址与 API Key" else "DSH Go 未启用，可在「设置」切换到本地 Agent",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.Warning,
                    modifier = Modifier.padding(start = 6.dp, bottom = 6.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    model.phoneDraft,
                    { model.phoneDraft = it },
                    Modifier.weight(1f),
                    placeholder = { Text("问助手…", color = LensColors.TextFaint) },
                    maxLines = 4,
                    shape = RoundedCornerShape(20.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = LensColors.Text, unfocusedTextColor = LensColors.Text,
                        focusedBorderColor = LensColors.Accent, unfocusedBorderColor = LensColors.Border,
                        cursorColor = LensColors.Accent,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (model.phoneDraft.isNotBlank() && !s.phoneRunning) {
                            model.error = null
                            model.send(com.openrayneo.android.AnswerSource.MOBILE_AGENT)
                        }
                    }),
                )
                if (s.phoneRunning) {
                    FilledIconButton(
                        onClick = { model.attempt { model.service().cancelAnswer(com.openrayneo.android.AnswerSource.MOBILE_AGENT) } },
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = LensColors.SurfaceAlt, contentColor = LensColors.Danger,
                        ),
                    ) { Icon(Icons.Outlined.Stop, "停止当前回答") }
                } else {
                    FilledIconButton(
                        onClick = {
                            model.error = null
                            model.send(com.openrayneo.android.AnswerSource.MOBILE_AGENT)
                        },
                        enabled = model.phoneDraft.isNotBlank(),
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = LensColors.Accent, contentColor = LensColors.Base,
                            disabledContainerColor = LensColors.SurfaceAlt, disabledContentColor = LensColors.TextFaint,
                        ),
                    ) { Icon(Icons.AutoMirrored.Outlined.Send, "发送") }
                }
            }
        }
    }

    // Mutating tool call: the brain is blocked on this answer (auto-deny after 30s).
    val pending = s.pendingTool
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { model.resolveTool(pending.id, false) },
            title = { Text("允许执行这个操作？", style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(pending.name, color = LensColors.Accent, style = MaterialTheme.typography.bodyMedium)
                    Text(pending.detail, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                }
            },
            confirmButton = {
                TextButton(onClick = { model.resolveTool(pending.id, true) }) { Text("允许", color = LensColors.Accent) }
            },
            dismissButton = {
                TextButton(onClick = { model.resolveTool(pending.id, false) }) { Text("拒绝", color = LensColors.TextMuted) }
            },
            containerColor = LensColors.Surface,
        )
    }
}

@Composable
private fun ChatTurn(question: String, answer: String, status: String = "", running: Boolean = false) {
    val showAnswer = answer.isNotBlank() || running || (question.isNotBlank() && status.isNotBlank())
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (question.isNotBlank()) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Text(
                    question,
                    modifier = Modifier
                        .widthIn(max = 300.dp)
                        .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 4.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                        .background(LensColors.AccentDim)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LensColors.Text,
                )
            }
        }
        if (showAnswer) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                Column(
                    Modifier
                        .widthIn(max = 320.dp)
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                        .background(LensColors.SurfaceAlt)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    if (answer.isNotBlank()) {
                        Text(answer, style = MaterialTheme.typography.bodyMedium, color = LensColors.Text)
                        if (running && status.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(status, style = MaterialTheme.typography.labelSmall, color = LensColors.TextMuted)
                        }
                    } else if (running) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = LensColors.Accent)
                            Text(status.ifBlank { "思考中…" }, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        }
                    } else {
                        Text(status.ifBlank { "—" }, style = MaterialTheme.typography.bodySmall, color = LensColors.Warning)
                    }
                }
            }
        }
    }
}

// ---- Glasses tab -------------------------------------------------------------

@Composable
internal fun GlassesScreen(
    model: com.openrayneo.android.AppModel,
    onConnect: () -> Unit,
    onToggleMirror: () -> Unit,
) {
    val s = model.state
    val linked = s.glasses.link.phase == com.openrayneo.android.LinkPhase.FULL
    GlassesHero(
        pose = s.glasses.link.phase.glassesPose(),
        connected = linked,
        linkText = s.glasses.displayDescription,
        displayText = s.mirrorStatus,
        mirrorActive = s.mirrorActive,
        lyricsOn = s.mirrorLyrics,
        navOn = s.mirrorNav,
        preview = s.hudPreview,
        error = model.error,
        devices = s.devices,
        onPickDevice = { device, bleOnly -> model.attempt { model.service().connect(device, bleOnly) } },
        onConnect = onConnect,
        onDisconnect = { model.attempt { model.service().disconnect() } },
        onToggleMirror = onToggleMirror,
        onSetFeatures = { lyrics, nav -> model.attempt { model.service().setMirrorFeatures(lyrics, nav) } },
    )
}

// ---- Memory tab --------------------------------------------------------------

@Composable
internal fun MemoryScreen(model: com.openrayneo.android.AppModel, onBack: (() -> Unit)? = null) {
    val records = model.state.conversation.records
    val notes = model.brainNotes
    // Records are bucketed by year-month-day-hour so a busy afternoon is one package instead of
    // twenty loose lines. State lives here because LazyListScope is not a composable context.
    var openHour by remember { mutableStateOf(setOf<Long>()) }
    val hourBuckets = remember(records) {
        records.take(120).groupBy { it.createdAt / 3_600_000L }.toList().sortedByDescending { it.first }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                if (onBack != null) {
                    TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) {
                        Text("‹ 返回", style = MaterialTheme.typography.labelMedium, color = LensColors.Accent)
                    }
                }
                Text("记忆", style = MaterialTheme.typography.headlineLarge)
                Text(
                    // Two different stores live on this page; the header must count both, not one of them twice.
                    when {
                        notes.isEmpty() && records.isEmpty() -> "还没有存下任何记忆"
                        notes.isEmpty() -> "${records.size} 段对话记录 · 还没让我记住事"
                        else -> "${notes.size} 条长期记忆 · ${records.size} 段对话记录"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = LensColors.Accent,
                )
            }
        }
        item {
            LensCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Storage, null, tint = LensColors.Accent)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("本地存储", style = MaterialTheme.typography.titleMedium)
                        Text("加密保存在此设备", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    }
                    Text("OK", style = MaterialTheme.typography.labelMedium, color = LensColors.Success)
                }
            }
        }
        item {
            LensCard {
                Column(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Psychology, null, tint = LensColors.Accent)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text("助手长期记忆", style = MaterialTheme.typography.titleMedium)
                            Text(
                                when {
                                    model.brainNotes.isEmpty() -> "还没有让我记住的事"
                                    model.brainNotes.size > 6 -> "${model.brainNotes.size} 条 · 下面只列最近 6 条"
                                    else -> "${model.brainNotes.size} 条 · 说“记住…”就会存这里"
                                },
                                style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                            )
                        }
                        if (model.brainNotes.isNotEmpty()) {
                            TextButton(onClick = { model.clearBrainNotes() }) {
                                Text("清空", color = LensColors.TextMuted)
                            }
                        }
                    }
                    model.brainNotes.takeLast(6).forEach { note ->
                        Text(
                            "· $note",
                            style = MaterialTheme.typography.bodySmall,
                            color = LensColors.TextMuted,
                            modifier = Modifier.padding(start = 36.dp, top = 6.dp),
                        )
                    }
                }
            }
        }
        item { SectionTitle("最近记录") }
        if (records.isEmpty()) {
            item {
                LensCard {
                    Box(Modifier.fillMaxWidth().height(80.dp), Alignment.Center) {
                        Text("暂无记录", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    }
                }
            }
        } else {
            items(hourBuckets.size) { index ->
                val (hour, group) = hourBuckets[index]
                val expanded = hour in openHour
                LensCard {
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(hourLabel(hour * 3_600_000L), style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${group.size} 段对话 · ${group.sumOf { it.derived.size }} 条回答" +
                                        if (group.size > 1) " · 点开看详情" else "",
                                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                                )
                            }
                            TextButton(onClick = {
                                openHour = if (expanded) openHour - hour else openHour + hour
                            }) {
                                Text(
                                    if (expanded) "收起" else "展开",
                                    style = MaterialTheme.typography.labelMedium, color = LensColors.Accent,
                                )
                            }
                        }
                        val shown = if (expanded) group else group.take(1)
                        for (rec in shown) {
                            // A title alone repeats ("日常记录"), so lead with what was actually said.
                            val head = rec.segments.firstOrNull()?.text?.trim()?.replace("\n", " ")
                            Text(
                                "· " + head?.take(20)?.takeIf { it.isNotBlank() }
                                    ?.let { if (head.length > 20) "$it…" else it }
                                    .orEmpty().ifBlank { rec.title },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (expanded) LensColors.Text else LensColors.TextMuted,
                                modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                            )
                            Text(
                                "  ${clockLabel(rec.createdAt)} · ${rec.segments.size} 段 · ${rec.derived.size} 条回答",
                                style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
                                modifier = Modifier.padding(start = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** "2026年12月16日 16时" — the package label for one hour of records. */
private fun hourLabel(at: Long): String =
    java.text.SimpleDateFormat("yyyy年M月d日 H时", java.util.Locale.CHINA).format(java.util.Date(at))

private fun clockLabel(at: Long): String =
    java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))

/** 今天零点，用来数"今天存了几段"。 */
private fun todayStart(): Long = java.util.Calendar.getInstance().apply {
    set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
    set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
}.timeInMillis

// ---- Assistant 页底部的记忆条 ------------------------------------------------

/**
 * 一行高的记忆入口。只报两个数，不做列表——完整归档是长列表，放进对话流会把对话挤走，
 * 所以这里只负责"让你知道我记住了"和"点进去看"。
 */
@Composable
private fun MemoryStrip(model: com.openrayneo.android.AppModel, onOpenMemory: () -> Unit) {
    val records = model.state.conversation.records
    val start = remember { todayStart() }
    val todayCount = remember(records, start) { records.count { it.createdAt >= start } }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(LensColors.SurfaceAlt)
            .clickable(onClick = onOpenMemory)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Storage, null, tint = LensColors.Accent, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("记忆", style = MaterialTheme.typography.labelMedium, color = LensColors.Text)
            Text(
                if (records.isEmpty() && model.brainNotes.isEmpty()) "还没有存下任何记忆"
                else "今天 $todayCount 段 · ${model.brainNotes.size} 条长期记忆",
                style = MaterialTheme.typography.labelSmall, color = LensColors.TextMuted,
            )
        }
        Text("查看", style = MaterialTheme.typography.labelMedium, color = LensColors.Accent)
    }
}

// ---- 模块页 ------------------------------------------------------------------

/** 一个模块的展示信息。刻意不带实时数据：拿不到的状态就写"待接"，不编数字。 */
private class ModuleEntry(
    val title: String,
    val desc: String,
    val icon: ImageVector,
    val ready: Boolean,
    val onClick: (() -> Unit)?,
)

@Composable
internal fun ModulesScreen(model: com.openrayneo.android.AppModel, onOpenMemory: () -> Unit, onBack: () -> Unit) {
    val s = model.state
    val records = s.conversation.records
    val entries = listOf(
        ModuleEntry(
            "记忆归档",
            if (records.isEmpty()) "还没有记录" else "${records.size} 段对话 · ${model.brainNotes.size} 条长期记忆",
            Icons.Outlined.Storage, true, onOpenMemory,
        ),
        ModuleEntry("天气", "眼镜首页卡片，按本机定位推送", Icons.Outlined.WbSunny, true, null),
        ModuleEntry("音乐", "歌词与控制走系统媒体会话", Icons.Outlined.QueueMusic, true, null),
        ModuleEntry("通知", "静默推送过滤后转发到眼镜", Icons.Outlined.NotificationsActive, true, null),
        ModuleEntry("邮件", "固件首页自带 mail 卡片，待接", Icons.Outlined.MailOutline, false, null),
        ModuleEntry("其他设备", "留给家电控制的模块位", Icons.Outlined.Home, false, null),
    )
    // 整屏浮层：滑屏返回 / 返回键回上一级，别退回桌面。
    BackHandler(onBack = onBack)
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp)) {
                Text("模块", style = MaterialTheme.typography.headlineLarge)
                Text(
                    "${entries.count { it.ready }} 个已接入 · ${entries.count { !it.ready }} 个待接",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.Accent,
                )
            }
        }
        // 卡片不能整卡 clickable（会被 LensCard 吞掉），所以可点的用一个独立的 TextButton。
        entries.forEach { entry ->
            item {
                LensCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            entry.icon, null,
                            tint = if (entry.ready) LensColors.Accent else LensColors.TextFaint,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(entry.title, style = MaterialTheme.typography.titleMedium)
                            Text(entry.desc, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        }
                        when {
                            entry.onClick != null -> TextButton(onClick = entry.onClick) {
                                Text("打开", style = MaterialTheme.typography.labelMedium, color = LensColors.Accent)
                            }
                            entry.ready -> Text(
                                "已接入", style = MaterialTheme.typography.labelSmall, color = LensColors.Success,
                            )
                            else -> Text(
                                "待固件", style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
                            )
                        }
                    }
                }
            }
        }
    }
}
