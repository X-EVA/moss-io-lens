// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.openrayneo.android.VoiceModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Per-model voice assets. Every pack has its own download and delete, so a build can be used with
 * cloud transcription only, or with offline recognition and no speaker diarization, or with
 * everything — the choice belongs to whoever installs it, not to the APK.
 */
@Composable
internal fun VoiceModelsCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // bump to re-read disk state after a download or delete
    var revision by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var message by remember { mutableStateOf<String?>(null) }

    LensCard {
        Text("语音模型", style = MaterialTheme.typography.titleMedium)
        Text(
            "按需下载，各自独立；不装哪个就少哪项能力，不影响其它功能",
            style = MaterialTheme.typography.labelSmall,
            color = LensColors.TextFaint,
        )
        Spacer(Modifier.height(10.dp))

        val packs = remember(revision) { VoiceModelStore.PACKS }
        packs.forEachIndexed { index, pack ->
            val installed = remember(revision, pack) { VoiceModelStore.installed(context, pack) }
            val downloaded = remember(revision, pack) { VoiceModelStore.onDisk(context, pack) }
            if (index > 0) HorizontalDivider(color = LensColors.Border, modifier = Modifier.padding(vertical = 8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when {
                        pack.bundled -> Icons.Outlined.Inventory2
                        installed -> Icons.Outlined.CheckCircle
                        else -> Icons.Outlined.CloudDownload
                    },
                    contentDescription = null,
                    tint = when {
                        pack.bundled -> LensColors.TextMuted
                        installed -> LensColors.Success
                        else -> LensColors.Warning
                    },
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(pack.label, style = MaterialTheme.typography.bodyMedium)
                    Text(pack.detail, style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
                    Text(
                        when {
                            pack.bundled -> "内置 · ${VoiceModelStore.sizeText(pack.approxBytes)}"
                            installed && downloaded -> "已下载 · ${VoiceModelStore.sizeText(VoiceModelStore.localBytes(context, pack))}"
                            installed -> "随包内置 · ${VoiceModelStore.sizeText(pack.approxBytes)}"
                            busy == pack.id -> "下载中 ${(progress * 100).toInt()}%"
                            else -> "未安装 · ${VoiceModelStore.sizeText(pack.approxBytes)}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (installed || pack.bundled) LensColors.Success else LensColors.Warning,
                    )
                    if (busy == pack.id) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        )
                    }
                }
                if (!pack.bundled) {
                    Spacer(Modifier.width(8.dp))
                    if (downloaded) {
                        TextButton(
                            onClick = {
                                VoiceModelStore.delete(context, pack)
                                revision++
                                message = "${pack.label} 已删除"
                            },
                            enabled = busy == null,
                        ) { Text("删除", color = LensColors.Danger) }
                    } else {
                        TextButton(
                            onClick = {
                                busy = pack.id
                                progress = 0f
                                message = null
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        VoiceModelStore.download(context, pack) { done, total ->
                                            progress = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
                                        }
                                    }
                                    busy = null
                                    revision++
                                    message = result.exceptionOrNull()?.let {
                                        "${pack.label} 下载失败：${it.message ?: "网络不可用"}"
                                    } ?: "${pack.label} 下载完成"
                                }
                            },
                            enabled = busy == null,
                        ) { Text("下载", color = LensColors.Accent) }
                    }
                }
            }
        }

        message?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = if (it.contains("失败")) LensColors.Danger else LensColors.TextMuted,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "下不动就换网络重试：默认走 huggingface.co，被墙时自动切 hf-mirror.com。",
            style = MaterialTheme.typography.labelSmall,
            color = LensColors.TextFaint,
        )
    }
}