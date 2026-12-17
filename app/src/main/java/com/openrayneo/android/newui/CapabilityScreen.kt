// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.openrayneo.android.LinkPhase
import com.openrayneo.android.LocalAsr
import org.json.JSONObject

/**
 * 功能全景 — every capability the app actually ships, in one page, with the honest state of each.
 * Buttons call the same tool path as MCP ([com.openrayneo.android.BridgeService.runTool]), so what
 * you see here is the real thing, not a mock.
 */
@Composable
internal fun CapabilityScreen(model: com.openrayneo.android.AppModel, onBack: () -> Unit) {
    val s = model.state
    val ctx = LocalContext.current
    val asrReady = runCatching { LocalAsr.ready(ctx, model.config) }.getOrDefault(false)
    val calendarOk = ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    val linked = s.glasses.link.phase == LinkPhase.FULL
    var result by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()

    fun run(name: String, label: String, args: JSONObject = JSONObject()) {
        if (busy.isNotBlank()) return
        busy = label
        model.attempt {
            model.service().runTool(name, args) { r ->
                busy = ""
                result = r.fold(
                    { "${label}：" + it.toString().take(220) },
                    { "${label} 失败：${it.message}" },
                )
                // The result card lives at the top; bring the user there instead of leaving
                // feedback three screens below the button they just pressed.
                scope.launch { scroll.animateScrollTo(0) }
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 20.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.ArrowBack, "返回", tint = LensColors.TextMuted) }
            Column(Modifier.weight(1f)) {
                Text("功能全景", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "这个 App 能做的全部事情 · 22 个工具、六个现场",
                    style = MaterialTheme.typography.bodySmall,
                    color = LensColors.Accent,
                )
            }
        }

        // ---- last tool result, kept at the top so feedback is where the eye lands ----
        if (result.isNotBlank()) {
            LensCard {
                Text("最近一次调用", style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
                Text(result, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            }
        }

        // ---- live status strip ----
        LensCard {
            Text("现在的状态", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(10.dp))
            val chips = listOf(
                "眼镜" to linked,
                "镜屏" to s.glasslyActive,
                "本地模型" to model.mobileModelConfigured,
                "离线识别" to asrReady,
                "通知监听" to s.notificationConnected,
                "日历" to calendarOk,
            )
            // Two rows of three: readable at 360dp, no clipping at 900dp.
            chips.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (label, on) ->
                        Row(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(LensColors.SurfaceAlt)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.size(6.dp).clip(CircleShape)
                                    .background(if (on) LensColors.Success else LensColors.TextFaint)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                label,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (on) LensColors.Text else LensColors.TextMuted,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        // ---- glasses / lens ----
        CapGroup(
            icon = Icons.Outlined.Visibility,
            title = "眼镜与镜屏",
            sub = "540 × 220 单页 4bit 画布，导航 + 歌词同屏，地图在时歌词压一行",
        ) {
            CapAction("读取设备状态", busy == "设备状态") { run("device_state", "设备状态") }
            CapAction("生成镜屏预演", busy == "镜屏预演") { run("display_preview", "镜屏预演") }
            CapAction("推一行字幕到镜片", busy == "推一行") {
                run("display_line", "推一行", JSONObject().put("text", "功能全景 · 显示链路正常"))
            }
            CapAction("轮播一格（歌词/导航互换）", busy == "轮播") { run("ticker_rotate", "轮播") }
            CapNote("镜屏一旦工作，通知会自动避让；导航只在路口亮起，不做全程常驻。")
        }

        // ---- voice ----
        CapGroup(
            icon = Icons.Outlined.Mic,
            title = "语音",
            sub = "唤醒 → 本机转写 → 本地智能核心 → 回显镜屏",
        ) {
            CapKey("唤醒词", "小雷小雷 / OK RayNeo（固件只认两个）")
            CapKey("离线识别", if (asrReady) "SenseVoice 就绪" else "未部署模型（需 228 MB）")
            CapKey("当前模式", s.conversation.mode.title + " · " + if (s.conversation.running) "运行中" else "待机")
            CapNote("「日常 / 会议 / 声音登记」在底部麦克风面板里切换；会议结束出纪要，声音登记用于区分谁在说话。")
        }

        // ---- schedule / reminder ----
        CapGroup(
            icon = Icons.Outlined.CalendarMonth,
            title = "日程、待办与提醒",
            sub = "待办存在本机，日程读写系统日历，提醒每 60 秒扫一次未来 24 小时",
        ) {
            CapAction("看今天的日程", busy == "今天日程") { run("calendar_today", "今天日程") }
            CapAction("看本地待办", busy == "待办") { run("todo_local_list", "待办") }
            CapAction("扫描提醒档位", busy == "提醒") { run("reminder_status", "提醒") }
            CapKey("日历权限", if (calendarOk) "已授予" else "未授予（设置里给读写日历）")
            CapNote("提醒只在到点前 20 分钟与 5 分钟各报一次，一轮只报最紧的一档。")
        }

        // ---- notifications ----
        CapGroup(
            icon = Icons.Outlined.Notifications,
            title = "通知与镜屏通知条",
            sub = "抓第三方通知，压进镜屏底部 52px，8 秒去重、每分钟最多 6 条",
        ) {
            CapAction("看最近通知", busy == "最近通知") { run("notify_recent", "最近通知") }
            CapAction("清空通知缓存", busy == "清空通知") { run("notify_clear", "清空通知") }
            CapKey("监听状态", s.notificationConnected.toString())
            CapNote("自己发的、空正文的、常驻的、群组摘要都丢弃，不会上镜。")
        }

        // ---- memory ----
        CapGroup(
            icon = Icons.Outlined.Psychology,
            title = "记忆",
            sub = "说「记住…」就落盘，下一轮直接拼进系统提示，不靠模型自觉",
        ) {
            CapKey("长期记忆", "${model.brainNotes.size} 条")
            CapAction("检索一次（车/密码）", busy == "检索") {
                run("memory_search", "检索", JSONObject().put("query", "车"))
            }
            CapNote("每轮都会把真实待办、今天日程、眼镜在线状态塞进上下文，所以它答得出现状。")
        }

        // ---- external interfaces ----
        CapGroup(
            icon = Icons.Outlined.Hub,
            title = "对外接口",
            sub = "App 本体是 MCP server；agent 可整体替换，显示与语音留在本机",
        ) {
            CapKey("MCP 地址", s.mcpUrl.ifBlank { "未启动" })
            CapKey("工具数", "22（模型可见 20）")
            CapKey("DSH 桥", "moss_status / moss_tools / moss_call")
            CapNote("DSH 插件只能拨「判断」，不能拨「权限」：日历、通知、蓝牙都在本 App 的 uid 上。")
        }

        // ---- honest gap list ----
        CapGroup(
            icon = Icons.Outlined.Construction,
            title = "还没通的",
            sub = "写在这里，免得以后把「有代码」当成「已验证」",
        ) {
            CapKey("真机语音链路", "未跑（模拟器无 native 库）")
            CapKey("镜屏缺块补传", "未实现（失败重发整帧）")
            CapKey("字库渲染文本", "未做（现在是位图帧）")
            CapNote("以上都写在过程文档里，等真机那一轮逐条过。")
        }

        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun CapGroup(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    sub: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    LensCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = LensColors.Accent, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                Text(sub, style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
            }
        }
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun CapAction(label: String, busy: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (busy) "执行中…" else label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (busy) LensColors.TextFaint else LensColors.Accent,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.Outlined.ChevronRight, null, tint = LensColors.TextFaint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun CapKey(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted, modifier = Modifier.width(96.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, color = LensColors.Text, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun CapNote(text: String) {
    Spacer(Modifier.height(4.dp))
    Text(text, style = MaterialTheme.typography.labelSmall, color = LensColors.TextFaint)
}

/** Small "›" affordance used by settings entries too. */
@Composable
internal fun SettingsEntry(title: String, sub: String, onClick: () -> Unit) {
    LensCard {
        Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(sub, style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            }
            TextButton(onClick = onClick) { Text("查看", color = LensColors.Accent) }
        }
    }
}