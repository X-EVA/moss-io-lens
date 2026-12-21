// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.newui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MicOff
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.moss.lens.AppModel
import com.moss.lens.newui.ApiSheet
import com.moss.lens.newui.CapabilityScreen
import com.moss.lens.newui.DeviceSettingsScreen
import com.moss.lens.newui.FirmwareScreen
import com.moss.lens.newui.VoiceModelsCard
import com.moss.lens.newui.kit.QuietPill
import com.moss.lens.newui.kit.SectionHeader
import com.moss.lens.newui.kit.SoftCard
import com.moss.lens.newui.theme.LocalMonet

/**
 * 设置页：四组、从上到下依次是「眼镜 → 模型与接口 → 语音 → 说明」。
 *
 * 分组不是装饰：这一页原来是一条没有标题的卡片长龙，用户找「固件升级」要一路滚。现在每组一个标题、
 * 组内不超过三张卡，滚到哪一组一眼就知道。
 *
 * 危险动作（固件）留在「眼镜」组最后，与亮度、睡眠这些日常开关分开。
 */
@Composable
internal fun MonetSettingsPage(model: AppModel) {
    val p = LocalMonet.current
    val cfg = model.config
    var showCapabilities by remember { mutableStateOf(false) }
    var showApi by remember { mutableStateOf(false) }
    var showDeviceSettings by remember { mutableStateOf(false) }
    var showFirmware by remember { mutableStateOf(false) }

    // 每次进设置页都对一次电池优化状态：用户可能刚从系统弹窗回来。
    androidx.compose.runtime.LaunchedEffect(Unit) { model.refreshBatteryState() }

    if (showCapabilities) return CapabilityScreen(model) { showCapabilities = false }
    if (showDeviceSettings) return DeviceSettingsScreen(model) { showDeviceSettings = false }
    if (showFirmware) return FirmwareScreen(model) { showFirmware = false }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 20.dp)) {
            Column(Modifier.padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 6.dp)) {
                Text("设置", style = MaterialTheme.typography.headlineLarge, color = p.ink)
                Text("模型、语音、对外接口", style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
            }

            // ── 外观 ─────────────────────────────────────────────────────────
            GroupLabel("外观")
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text("主题", style = MaterialTheme.typography.titleMedium, color = p.ink)
                Spacer(Modifier.height(4.dp))
                Text("跟随系统，或固定浅色 / 深色", style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
                Spacer(Modifier.height(10.dp))
                val modes = listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    modes.forEach { (value, label) ->
                        val selected = model.appearance == value
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(100.dp))
                                .background(if (selected) p.primary else p.cardRaised)
                                .clickable { model.changeAppearance(value) }
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                        ) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) p.onPrimary else p.inkSoft,
                            )
                        }
                    }
                }
            }

            // ── 眼镜 ─────────────────────────────────────────────────────────
            GroupLabel("眼镜")
            SettingsRow(
                title = "眼镜设置",
                sub = "亮度、画面高度与距离、唤醒角度、自动休眠、头控、旋钮、语言、隐私",
                action = "查看",
                onClick = { showDeviceSettings = true },
            )
            SettingsRow(
                title = "功能全景",
                sub = "32 个工具、六个现场，连「还没通的」一起列出来",
                action = "查看",
                onClick = { showCapabilities = true },
            )
            SettingsRow(
                title = "固件升级",
                sub = "选包、预检、把固件推给眼镜 · 会写坏设备，进去先读风险声明",
                action = "查看",
                danger = true,
                onClick = { showFirmware = true },
            )

            // ── 后台运行 ─────────────────────────────────────────────────────
            GroupLabel("后台运行")
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("后台常驻", style = MaterialTheme.typography.titleMedium, color = p.ink)
                        Text(
                            if (model.state.serviceForeground) "前台服务运行中 · 划掉任务卡也在跑"
                            else "未常驻 · 只跟随界面存活",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (model.state.serviceForeground) p.ok else p.warn,
                        )
                    }
                    Switch(
                        checked = model.alwaysOn,
                        onCheckedChange = { model.setAlwaysOnMode(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = p.onPrimary,
                            checkedTrackColor = p.primary,
                            uncheckedThumbColor = p.inkFaint,
                            uncheckedTrackColor = p.cardRaised,
                            uncheckedBorderColor = p.hairline,
                        ),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "开着的时候，Agent 回复、本机 MCP 入口、眼镜连接、工具计时在锁屏 / 切后台 / 划掉任务卡之后继续跑；关掉只为省电，切后台就可能被系统回收。",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("电池优化", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                        Text(
                            if (model.batteryExempt) "已豁免，Doze 不会掐后台轮次"
                            else "受系统限制 · 长时间待机后可能延迟醒",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (model.batteryExempt) p.ok else p.warn,
                        )
                    }
                    QuietPill(
                        if (model.batteryExempt) "已加入白名单" else "加入白名单",
                        onClick = { model.requestIgnoreBatteryOptimizations() },
                    )
                }
                Text(
                    "通知栏那条「Moss」通知就是常驻凭证，上面能直接停服务。",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.inkFaint,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            // ── 模型与接口 ───────────────────────────────────────────────────
            GroupLabel("模型与接口")
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Icon(Icons.Outlined.Memory, null, tint = p.primary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("模型 API", style = MaterialTheme.typography.titleMedium, color = p.ink)
                        Text(
                            if (model.mobileModelConfigured) "已配置 · 直连" else "未配置 · 现在只能回退 DSH Go",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (model.mobileModelConfigured) p.ok else p.warn,
                        )
                    }
                    QuietPill("配置", onClick = { showApi = true })
                }
                Spacer(Modifier.height(10.dp))
                Text(cfg.optString("modelName", "—"), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                Text(cfg.optString("modelUrl", "—"), style = MaterialTheme.typography.labelSmall, color = p.inkFaint)
                if (cfg.optString("modelFallbacks").isNotBlank()) {
                    Text("备用：" + cfg.optString("modelFallbacks"), style = MaterialTheme.typography.labelSmall, color = p.inkFaint)
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "地址、模型、Key、备用链，可先测连通性再保存。",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.inkFaint,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动摘要", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                        Text(
                            "关掉后录音结束不再把完整转写和人物名单发给模型，只保留手动整理。",
                            style = MaterialTheme.typography.labelSmall,
                            color = p.inkFaint,
                        )
                    }
                    Switch(
                        checked = cfg.optBoolean("autoSummary", true),
                        onCheckedChange = { model.setAutoSummary(it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = p.onPrimary,
                            checkedTrackColor = p.primary,
                            uncheckedThumbColor = p.inkFaint,
                            uncheckedTrackColor = p.cardRaised,
                            uncheckedBorderColor = p.hairline,
                        ),
                    )
                }
            }

            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text("MCP 接入（外部 agent 用）", style = MaterialTheme.typography.titleMedium, color = p.ink)
                Spacer(Modifier.height(6.dp))
                Text(
                    "本应用本身是一个 MCP server：导航、歌词、设备状态、镜屏、待办、日程、通知、记忆，共 32 个工具。接上地址即可整体替换内置 agent。",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
                Spacer(Modifier.height(10.dp))
                Text(model.state.mcpUrl.ifBlank { "未启动" }, style = MaterialTheme.typography.bodySmall, color = p.primary)
                if (model.state.mcpError.isNotBlank()) {
                    Text(
                        "启动失败：${model.state.mcpError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = p.warn,
                    )
                }
                Text(
                    // Token 不在屏上明文显示：截图、投屏、旁人一眼都可能泄露。要完整串用下面的复制按钮。
                    if (model.state.mcpToken.isBlank()) "Bearer —"
                    else "Bearer ••••••••${model.state.mcpToken.takeLast(4)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
                Spacer(Modifier.height(8.dp))
                val clipboard = LocalClipboardManager.current
                QuietPill(
                    "复制 URL + Token",
                    onClick = {
                        clipboard.setText(
                            AnnotatedString("{\"url\":\"${model.state.mcpUrl}\",\"token\":\"${model.state.mcpToken}\"}")
                        )
                    },
                )
            }

            // ── 语音 ─────────────────────────────────────────────────────────
            GroupLabel("语音")
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                val ctx = LocalContext.current
                val asrReady = runCatching { com.moss.lens.LocalAsr.ready(ctx, cfg) }.getOrDefault(false)
                val asrDir = runCatching { com.moss.lens.LocalAsr.folder(ctx, cfg) }.getOrNull()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.Icon(
                        if (asrReady) Icons.Outlined.Mic else Icons.Outlined.MicOff,
                        null,
                        tint = if (asrReady) p.ok else p.warn,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("离线识别", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                        Text(
                            if (asrReady) "SenseVoice 已就绪，断网也能转写" else "未就绪 · 在下面的「语音模型」里下载",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (asrReady) p.ok else p.warn,
                        )
                    }
                }
                asrDir?.let {
                    Text(
                        it.replace("/storage/emulated/0/Android/data/", "…/"),
                        style = MaterialTheme.typography.labelSmall,
                        color = p.inkFaint,
                        modifier = Modifier.padding(start = 30.dp, top = 4.dp),
                    )
                }

                Spacer(Modifier.height(14.dp))
                val voiceWakeCfg = model.state.deviceSettings.settings.optJSONObject("voiceAssistantConfig")
                val voiceWakeOn = voiceWakeCfg?.let { obj ->
                    when (val v = obj.opt("voiceWakeup")) {
                        is Boolean -> v
                        is Number -> v.toInt() == 1
                        else -> null
                    }
                }
                var wakeEnabled by remember(voiceWakeOn) { mutableStateOf(voiceWakeOn ?: true) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("语音唤醒", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                        Text(
                            when (voiceWakeOn) {
                                true -> "眼镜当前允许唤醒"
                                false -> "眼镜当前已禁用唤醒，连接时会自动恢复"
                                null -> "连接眼镜后读取状态"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (voiceWakeOn == false) p.warn else p.inkSoft,
                        )
                    }
                    Switch(
                        checked = wakeEnabled,
                        onCheckedChange = { wakeEnabled = it },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = p.onPrimary,
                            checkedTrackColor = p.primary,
                            uncheckedThumbColor = p.inkFaint,
                            uncheckedTrackColor = p.cardRaised,
                            uncheckedBorderColor = p.hairline,
                        ),
                    )
                }
                if (voiceWakeOn != null) {
                    QuietPill(
                        "应用语音唤醒",
                        onClick = { model.attempt { model.service().deviceSettings.voiceWake(wakeEnabled) } },
                    )
                }

                Spacer(Modifier.height(14.dp))
                Text("唤醒词", style = MaterialTheme.typography.bodyMedium, color = p.ink)
                Text(
                    "眼镜固件里只有两个词，这里只能切换，不能自定义",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuietPill("小雷小雷", onClick = { model.attempt { model.service().deviceSettings.wakeWord(1) } })
                    QuietPill("OK RayNeo", onClick = { model.attempt { model.service().deviceSettings.wakeWord(2) } })
                }
                Text(
                    "改这两个词要动固件；自定义词走手机端唤醒，等真机验完 always-on 音频再上。",
                    style = MaterialTheme.typography.labelSmall,
                    color = p.inkFaint,
                )
            }

            ViewModelCardHost()

            // ── 说明 ─────────────────────────────────────────────────────────
            GroupLabel("说明")
            SoftCard(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                Text("Key 加密保存在此设备（Android Keystore），不会上传；换手机要重新填。", style = MaterialTheme.typography.bodySmall, color = p.inkSoft)
                Text(
                    "Moss · 旁听助手 v${com.moss.lens.BuildConfig.VERSION_NAME} · 全程本机运行，模型只出文字",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        if (showApi) ApiSheet(model) { showApi = false }
    }
}

@Composable
private fun GroupLabel(text: String) {
    Box(Modifier.padding(start = 22.dp, end = 22.dp, top = 18.dp, bottom = 6.dp)) {
        SectionHeader(text)
    }
}

/** 一行式入口：标题 + 说明 + 右侧动作，整行可点。 */
@Composable
private fun SettingsRow(
    title: String,
    sub: String,
    action: String,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val p = LocalMonet.current
    SoftCard(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        onClick = onClick,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (danger) p.danger else p.ink,
                modifier = Modifier.weight(1f),
            )
            Text(action, style = MaterialTheme.typography.labelMedium, color = if (danger) p.danger else p.primary)
            androidx.compose.material3.Icon(Icons.Outlined.ChevronRight, null, tint = p.inkFaint, modifier = Modifier.size(18.dp))
        }
        Text(sub, style = MaterialTheme.typography.bodySmall, color = p.inkSoft, modifier = Modifier.padding(top = 4.dp))
    }
}

/** 语音模型卡片保留原实现（自带下载与进度），这里只负责给它一个位置。 */
@Composable
private fun ViewModelCardHost() {
    VoiceModelsCard()
}