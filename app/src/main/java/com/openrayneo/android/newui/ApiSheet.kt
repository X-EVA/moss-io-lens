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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/**
 * API 设置窗口 — the local agent's endpoint, model, key and fallback chain, with a real
 * connectivity test before you save. Everything stays on this device (AppSettings encrypts it).
 */
@Composable
internal fun ApiSheet(model: com.openrayneo.android.AppModel, onClose: () -> Unit) {
    val cfg = model.config
    var url by remember(cfg) { mutableStateOf(cfg.optString("modelUrl", NIM_URL)) }
    var name by remember(cfg) { mutableStateOf(cfg.optString("modelName", QWEN_MODEL)) }
    var key by remember(cfg) { mutableStateOf(cfg.optString("modelKey", "")) }
    var fallbacks by remember(cfg) { mutableStateOf(cfg.optString("modelFallbacks", "")) }
    var local by remember(cfg) { mutableStateOf(cfg.optString("mobileAgentBackend", "local") == "local") }
    var reveal by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }
    var testOk by remember { mutableStateOf(false) }
    val scrim = remember { MutableInteractionSource() }
    // Back must close the window, not the activity.
    androidx.activity.compose.BackHandler { onClose() }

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
                .fillMaxHeight(0.92f)
                .clip(RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                .background(LensColors.Surface)
                .clickable(interactionSource = scrim, indication = null) { }
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("模型 API", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "本地 Agent 用这个地址思考；Key 只留在这台设备",
                        style = MaterialTheme.typography.bodySmall,
                        color = LensColors.TextMuted,
                    )
                }
                Icon(
                    Icons.Outlined.Close,
                    "关闭",
                    tint = LensColors.TextMuted,
                    modifier = Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onClose).padding(8.dp),
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceChip("本地 Agent", local) { local = true }
                ChoiceChip("DSH Go 外部", !local) { local = false }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (local) "模型直连，工具在本机执行" else "把整轮对话交给 DSH Go，工具仍在眼镜侧",
                style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
            )

            Spacer(Modifier.height(16.dp))
            FieldLabel("服务地址")
            OutlinedTextField(
                url, { url = it },
                Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("https://integrate.api.nvidia.com/v1", color = LensColors.TextFaint) },
                colors = lensApiFieldColors(),
            )
            Spacer(Modifier.height(12.dp))
            FieldLabel("模型名称")
            OutlinedTextField(
                name, { name = it },
                Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("qwen/qwen4-35b-a3b", color = LensColors.TextFaint) },
                colors = lensApiFieldColors(),
            )
            Spacer(Modifier.height(12.dp))
            FieldLabel("API Key")
            OutlinedTextField(
                key, { key = it },
                Modifier.fillMaxWidth(), singleLine = true,
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    Icon(
                        if (reveal) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        "显示 Key",
                        tint = LensColors.TextMuted,
                        modifier = Modifier.clickable { reveal = !reveal },
                    )
                },
                colors = lensApiFieldColors(),
            )
            Spacer(Modifier.height(12.dp))
            FieldLabel("备用模型（可选，逗号分隔）")
            OutlinedTextField(
                fallbacks, { fallbacks = it },
                Modifier.fillMaxWidth(),
                placeholder = { Text("minimaxai/minimax-m3.1-flash, z-ai/glm-5.3-flash", color = LensColors.TextFaint) },
                colors = lensApiFieldColors(),
            )
            Text(
                "主模型挂死或返回 DEGRADED 时自动切，10 分钟后回主模型。",
                style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
            )

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        if (testing) return@OutlinedButton
                        testing = true
                        testResult = ""
                        testOk = false
                        val u = url.trim().trimEnd('/') + "/models"
                        val k = key.trim()
                        Thread {
                            val text = runCatching {
                                val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                                conn.requestMethod = "GET"
                                conn.connectTimeout = 6000
                                conn.readTimeout = 9000
                                conn.setRequestProperty("Authorization", "Bearer $k")
                                val code = conn.responseCode
                                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                                val count = Regex("\"id\"").findAll(body).count()
                                testOk = code in 200..299
                                if (code in 200..299) "连接正常 · HTTP $code · 模型 $count 个"
                                else "HTTP $code · ${body.take(120)}"
                            }.getOrElse { "连不上：${it.message}" }
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                testResult = text
                                testing = false
                            }
                        }.start()
                    },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(if (testing) "测试中…" else "测试连接", color = LensColors.Accent)
                }
                Button(
                    onClick = {
                        model.saveConfig(
                            mapOf(
                                "modelUrl" to url.trim(),
                                "modelName" to name.trim(),
                                "modelKey" to key.trim(),
                                "mobileAgentBackend" to if (local) "local" else "dsh",
                                "modelFallbacks" to fallbacks.trim(),
                            )
                        )
                        onClose()
                    },
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("保存") }
            }
            if (testResult.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    testResult,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (testOk) LensColors.Success else LensColors.Warning,
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { url = NIM_URL; name = QWEN_MODEL }) {
                    Text("NIM Qwen", color = LensColors.Accent)
                }
                TextButton(onClick = { url = "https://api.deepseek.com/v1"; name = "deepseek-chat" }) {
                    Text("DeepSeek", color = LensColors.Accent)
                }
            }
            Text(
                "Key 走 Android Keystore 加密；换模型后第一轮会重新预热，约 0.8 秒。",
                style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint,
            )
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = LensColors.TextMuted,
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) LensColors.AccentDim.copy(alpha = 0.35f) else LensColors.SurfaceAlt)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(6.dp).clip(CircleShape)
                .background(if (selected) LensColors.Success else LensColors.TextFaint)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) LensColors.Text else LensColors.TextMuted,
        )
    }
}

@Composable
private fun lensApiFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = LensColors.Text, unfocusedTextColor = LensColors.Text,
    focusedBorderColor = LensColors.Accent, unfocusedBorderColor = LensColors.Border,
    focusedLabelColor = LensColors.Accent, unfocusedLabelColor = LensColors.TextMuted,
    cursorColor = LensColors.Accent,
)

internal object ApiDefaults {
    const val NIM_URL = "https://integrate.api.nvidia.com/v1"
    const val QWEN_MODEL = "qwen/qwen4-35b-a3b"
}

private val NIM_URL = ApiDefaults.NIM_URL
private val QWEN_MODEL = ApiDefaults.QWEN_MODEL