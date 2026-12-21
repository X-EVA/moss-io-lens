// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.newui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moss.lens.ConversationMode
import com.moss.lens.ConversationSource
import com.moss.lens.LinkPhase
import com.moss.lens.LocalAsr
import kotlinx.coroutines.delay

/**
 * Talk sheet — the center dock button finally has somewhere to go.
 * One job: start / stop a voice round, and say honestly why it cannot start right now.
 */
@Composable
internal fun TalkSheet(model: com.moss.lens.AppModel, onClose: () -> Unit) {
    val s = model.state
    val conv = s.conversation
    val linked = s.glasses.link.phase == LinkPhase.FULL
    val ctx = LocalContext.current
    val asrReady = remember(conv.modelReady) {
        runCatching { LocalAsr.ready(ctx, model.config) }.getOrDefault(false)
    }
    val lastLine = conv.segments.lastOrNull()?.text.orEmpty()
    val scrim = remember { MutableInteractionSource() }
    androidx.activity.compose.BackHandler { onClose() }
    var mode by remember { mutableStateOf(if (conv.running) conv.mode else ConversationMode.DAILY) }

    // 一轮回答说完后就没人管这块浮层了：20 秒没新输出、没碰屏幕就自己收起来。
    // 计时以「最后一条字幕 + 是否还在听 + 手指有没有碰过」为键，任何一条变化都从头数。
    var touchedAt by remember { mutableIntStateOf(0) }
    var remaining by remember { mutableIntStateOf(0) }
    val idleCountdown = !conv.running && conv.segments.isNotEmpty()
    LaunchedEffect(conv.segments.size, conv.running, touchedAt) {
        if (!idleCountdown) { remaining = 0; return@LaunchedEffect }
        for (left in AUTO_CLOSE_SECONDS downTo 1) {
            remaining = left
            delay(1000)
        }
        remaining = 0
        onClose()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xC4000000))
            .clickable(interactionSource = scrim, indication = null) { onClose() },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                .background(LensColors.Surface)
                .clickable(interactionSource = scrim, indication = null) { touchedAt++ }
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("语音", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "说一句，镜屏和助手同时接住",
                        style = MaterialTheme.typography.bodySmall,
                        color = LensColors.TextMuted,
                    )
                }
                Icon(
                    Icons.Outlined.Close,
                    "关闭",
                    tint = LensColors.TextMuted,
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .clickable { onClose() }
                        .padding(8.dp),
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(if (linked) "眼镜 已连接" else "眼镜 未连接", linked)
                Pill(if (asrReady) "离线识别 就绪" else "离线识别 未就绪", asrReady)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConversationMode.entries.forEach { m ->
                    Pill(
                        m.title,
                        mode == m,
                        onClick = if (conv.running) null else { { mode = m } },
                    )
                }
            }

            // 声音登记模式原本只能录不能存：保存按钮在已经走不到的旧语音设置页里。
            if (mode == ConversationMode.ENROLL || conv.mode == ConversationMode.ENROLL) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "人声 ${conv.enrollmentTotalSeconds.toInt()} 秒 · 一致样本 ${conv.enrollmentSeconds.toInt()} 秒",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextMuted,
                )
                Spacer(Modifier.height(6.dp))
                Pill(
                    "保存我的声音",
                    conv.enrollmentReady || conv.enrollmentCanConfirm,
                    onClick = {
                        model.attempt { model.service().conversations.saveEnrollment("我", true, null) }
                    },
                )
            }

            Spacer(Modifier.height(18.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .size(96.dp)
                        .clip(CircleShape)
                        .background(if (conv.running) LensColors.SurfaceAlt else LensColors.Accent)
                        .clickable {
                            when {
                                conv.running -> model.attempt { model.service().conversations.stop() }
                                !linked -> model.error = "请先连接眼镜，再开始语音"
                                !asrReady -> model.error = "离线识别模型未就绪：先把 model.int8.onnx 与 tokens.txt 放进 voice-models"
                                else -> model.attempt {
                                    model.service().startConversation(
                                        mode,
                                        ConversationSource.NATIVE,
                                    )
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (conv.running) Icons.Outlined.Stop else Icons.Outlined.Mic,
                        if (conv.running) "结束" else "开始聆听",
                        tint = if (conv.running) LensColors.Danger else LensColors.Base,
                        modifier = Modifier.size(40.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                if (conv.running) "正在听，点一下结束" else "点一下开始一轮",
                style = MaterialTheme.typography.labelSmall,
                color = LensColors.TextMuted,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )

            Spacer(Modifier.height(14.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(LensColors.SurfaceAlt)
                    .padding(14.dp)
                    .heightIn(max = 150.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    conv.status.ifBlank { "还没有开始" },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (conv.running) LensColors.Accent else LensColors.TextMuted,
                )
                if (lastLine.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(lastLine, style = MaterialTheme.typography.bodyMedium, color = LensColors.Text)
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    conv.running -> "一轮说完后 $AUTO_CLOSE_SECONDS 秒自动收起，点麦克风可以提前结束"
                    remaining in 1..AUTO_CLOSE_SECONDS -> "$remaining 秒后自动收起 · 碰一下这块面板重新计时"
                    else -> "回答输出完之后 $AUTO_CLOSE_SECONDS 秒自动收起"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (remaining in 1..5) LensColors.Warning else LensColors.TextFaint,
                modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center,
            )

            val err = model.error
            if (!err.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(err, style = MaterialTheme.typography.labelSmall, color = LensColors.Danger)
            } else if (!asrReady) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "模拟器上没有语音原生库，这一层只能上真机验；真机前把 228 MB 模型导进 voice-models 目录。",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.Warning,
                )
            }
        }
    }
}

/** 一轮说完后浮层自己收起来的等待秒数。 */
private const val AUTO_CLOSE_SECONDS = 20

@Composable
private fun Pill(text: String, on: Boolean, onClick: (() -> Unit)? = null) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (on) LensColors.AccentDim.copy(alpha = 0.35f) else LensColors.SurfaceAlt)
            .clickable(enabled = onClick != null) { onClick?.invoke() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(if (on) LensColors.Success else LensColors.TextFaint),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (on) LensColors.Text else LensColors.TextMuted,
        )
    }
}