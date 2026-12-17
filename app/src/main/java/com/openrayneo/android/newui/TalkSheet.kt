// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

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
import androidx.compose.runtime.getValue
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
import com.openrayneo.android.ConversationMode
import com.openrayneo.android.ConversationSource
import com.openrayneo.android.LinkPhase
import com.openrayneo.android.LocalAsr

/**
 * Talk sheet — the center dock button finally has somewhere to go.
 * One job: start / stop a voice round, and say honestly why it cannot start right now.
 */
@Composable
internal fun TalkSheet(model: com.openrayneo.android.AppModel, onClose: () -> Unit) {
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
                .clickable(interactionSource = scrim, indication = null) { }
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