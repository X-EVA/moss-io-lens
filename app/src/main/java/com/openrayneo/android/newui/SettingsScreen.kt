// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

/**
 * Settings: one entry to the full capability map, one window for the model API, plus the voice
 * and MCP cards that used to be the whole page.
 */
@Composable
internal fun SettingsScreen(model: com.openrayneo.android.AppModel) {
    val cfg = model.config
    var showCapabilities by remember { mutableStateOf(false) }
    var showApi by remember { mutableStateOf(false) }
    var showDeviceSettings by remember { mutableStateOf(false) }
    var showFirmware by remember { mutableStateOf(false) }

    if (showCapabilities) {
        CapabilityScreen(model) { showCapabilities = false }
        return
    }
    if (showDeviceSettings) {
        DeviceSettingsScreen(model, onBack = { showDeviceSettings = false })
        return
    }
    if (showFirmware) {
        FirmwareScreen(model, onBack = { showFirmware = false })
        return
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 10.dp)) {
                Text("设置", style = MaterialTheme.typography.headlineLarge)
                Text("Moss · 模型、语音、对外接口", style = MaterialTheme.typography.bodySmall, color = LensColors.Accent)
            }

            SettingsEntry(
                "功能全景",
                "这个 App 能做的 32 个工具、六个现场，连「还没通的」一起列出来",
            ) { showCapabilities = true }

            SettingsEntry(
                "眼镜设置",
                "显示亮度、画面高度与距离、唤醒角度、自动休眠、头控、旋钮、语音唤醒、语言、隐私与单位",
            ) { showDeviceSettings = true }

            SettingsEntry(
                "固件升级",
                "选包、预检、把固件推给眼镜 · 会写坏设备，进去先读风险声明",
            ) { showFirmware = true }

            LensCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Memory, null, tint = LensColors.Accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("模型 API", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (model.mobileModelConfigured) "已配置 · 直连" else "未配置 · 现在只能回退 DSH Go",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (model.mobileModelConfigured) LensColors.Success else LensColors.Warning,
                        )
                    }
                    TextButton(onClick = { showApi = true }) { Text("配置", color = LensColors.Accent) }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    cfg.optString("modelName", "—"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LensColors.Text,
                )
                Text(
                    cfg.optString("modelUrl", "—"),
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
                if (cfg.optString("modelFallbacks").isNotBlank()) {
                    Text(
                        "备用：" + cfg.optString("modelFallbacks"),
                        style = MaterialTheme.typography.labelSmall,
                        color = LensColors.TextFaint,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "点「配置」打开独立窗口：地址、模型、Key、备用链，可先测试连通性再保存。",
                    style = MaterialTheme.typography.labelSmall,
                    color = LensColors.TextFaint,
                )
            }

            LensCard {
                Text("语音", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val ctx = androidx.compose.ui.platform.LocalContext.current
                val asrReady = runCatching { com.openrayneo.android.LocalAsr.ready(ctx, cfg) }.getOrDefault(false)
                val asrDir = runCatching { com.openrayneo.android.LocalAsr.folder(ctx, cfg) }.getOrNull()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (asrReady) Icons.Outlined.Mic else Icons.Outlined.MicOff,
                        null,
                        tint = if (asrReady) LensColors.Success else LensColors.Warning,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("离线识别", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (asrReady) "SenseVoice 已就绪，断网也能转写"
                            else "未就绪 · 在下面的“语音模型”里下载",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (asrReady) LensColors.Success else LensColors.Warning,
                        )
                    }
                }
                asrDir?.let {
                    Text(
                        it.replace("/storage/emulated/0/Android/data/", "…/"),
                        style = MaterialTheme.typography.labelSmall,
                        color = LensColors.TextFaint,
                        modifier = Modifier.padding(start = 30.dp, top = 4.dp),
                    )
                }
                Spacer(Modifier.height(12.dp))
                val voiceWakeCfg = model.state.deviceSettings.settings.optJSONObject("voiceAssistantConfig")
                val voiceWakeOn = voiceWakeCfg?.let { cfgObj ->
                    val v = cfgObj.opt("voiceWakeup")
                    when (v) { is Boolean -> v; is Number -> v.toInt() == 1; else -> null }
                }
                var wakeEnabled by remember(voiceWakeOn) { mutableStateOf(voiceWakeOn ?: true) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("语音唤醒", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            when (voiceWakeOn) {
                                true -> "眼镜当前允许唤醒"
                                false -> "眼镜当前已禁用唤醒，连接时会自动恢复"
                                null -> "连接眼镜后读取状态"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (voiceWakeOn == false) LensColors.Warning else LensColors.TextMuted,
                        )
                    }
                    Switch(checked = wakeEnabled, onCheckedChange = { wakeEnabled = it })
                }
                if (voiceWakeOn != null) {
                    TextButton(onClick = { model.attempt { model.service().deviceSettings.voiceWake(wakeEnabled) } }) {
                        Text("应用语音唤醒", color = LensColors.Accent)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("唤醒词", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "眼镜固件里只有两个词，这里只能切换，不能自定义",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { model.attempt { model.service().deviceSettings.wakeWord(1) } }) {
                        Text("小雷小雷", color = LensColors.Accent)
                    }
                    TextButton(onClick = { model.attempt { model.service().deviceSettings.wakeWord(2) } }) {
                        Text("OK RayNeo", color = LensColors.Accent)
                    }
                }
                Text(
                    "改这两个词要动固件；自定义词走手机端唤醒，等真机验完 always-on 音频再上。",
                    style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
                )
            }

            VoiceModelsCard()

            LensCard {
                Text("MCP 接入（外部 agent 用）", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "本应用本身是一个 MCP server：导航、歌词、设备状态、镜屏、待办、日程、通知、记忆，共 32 个工具。接上地址即可整体替换内置 agent。",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    model.state.mcpUrl.ifBlank { "未启动" },
                    style = MaterialTheme.typography.bodySmall, color = LensColors.Accent,
                )
                Text(
                    "Bearer ${model.state.mcpToken.ifBlank { "—" }}",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                )
                Spacer(Modifier.height(8.dp))
                val clipboard = LocalClipboardManager.current
                TextButton(onClick = {
                    clipboard.setText(
                        AnnotatedString("{\"url\":\"${model.state.mcpUrl}\",\"token\":\"${model.state.mcpToken}\"}")
                    )
                }) { Text("复制 URL + Token", color = LensColors.Accent) }
            }

            LensCard {
                Text("说明", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Key 加密保存在此设备（Android Keystore），不会上传；换手机要重新填。",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted,
                )
                Text(
                    "Moss · 旁听助手 v1.4.1-moss · 全程本机运行，模型只出文字",
                    style = MaterialTheme.typography.bodySmall, color = LensColors.TextFaint,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Spacer(Modifier.height(28.dp))
        }

        if (showApi) ApiSheet(model) { showApi = false }
    }
}

