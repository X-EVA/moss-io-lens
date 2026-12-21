// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.newui.pages

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Navigation
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.moss.lens.AppModel
import com.moss.lens.LinkPhase
import com.moss.lens.deviceFlag
import com.moss.lens.deviceInt
import com.moss.lens.newui.kit.InfoRow
import com.moss.lens.newui.kit.PillTone
import com.moss.lens.newui.kit.PrimaryPill
import com.moss.lens.newui.kit.QuietPill
import com.moss.lens.newui.kit.SectionHeader
import com.moss.lens.newui.kit.SoftCard
import com.moss.lens.newui.kit.StatusPill
import com.moss.lens.newui.theme.LocalMonet
import kotlinx.coroutines.delay

/**
 * 眼镜页，自上而下五段：状态、产品图、亮度、画面、宫格。
 *
 * Why this order: the page is opened to answer one of two questions —「连上了吗」or「把它调一下」.
 * Both are above the fold, everything exploratory is below.
 *
 * Every device value on this page is read back from the glasses, never assumed: a slider that shows
 * a remembered number instead of the glasses' own is the single most common way a companion app
 * lies. Writes happen on release only (300 ms coalescing), because the panel applies brightness
 * per message and a drag would otherwise send thirty of them.
 */
@Composable
internal fun MonetGlassesPage(
    model: AppModel,
    onConnect: () -> Unit,
    onToggleMirror: () -> Unit,
    onToggleAppsAnswer: () -> Unit = {},
    onOpenDeviceSettings: () -> Unit,
    onOpenModules: () -> Unit,
    devices: List<com.moss.lens.RayneoConnection.Device> = emptyList(),
    onPickDevice: (com.moss.lens.RayneoConnection.Device, Boolean) -> Unit = { _, _ -> },
) {
    val p = LocalMonet.current
    val s = model.state
    val linked = s.glasses.link.phase == LinkPhase.FULL
    val snapshot = s.deviceSettings
    val editable = linked && snapshot.loaded && !snapshot.busy

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        // ── 状态 ──────────────────────────────────────────────────────────────
        Row(
            Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("眼镜", style = MaterialTheme.typography.headlineLarge, color = p.ink)
                Text(
                    s.glasses.displayDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkSoft,
                )
            }
            when {
                linked && s.mirrorActive -> StatusPill("镜屏运行中", PillTone.Accent)
                linked -> StatusPill("已连接", PillTone.Live)
                s.glasses.link.phase == LinkPhase.SCANNING -> StatusPill("扫描中", PillTone.Warn)
                s.glasses.link.phase == LinkPhase.CONNECTING -> StatusPill("连接中", PillTone.Warn)
                else -> StatusPill("未连接", PillTone.Idle)
            }
        }

        if (model.error != null) {
            Text(
                model.error!!,
                style = MaterialTheme.typography.bodySmall,
                color = p.danger,
                modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 10.dp),
            )
        }

        // ── 产品图 ────────────────────────────────────────────────────────────
        SoftCard(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            padding = 0.dp,
            onClick = { if (linked) model.attempt { model.service().disconnect() } else onConnect() },
        ) {
            Box(Modifier.fillMaxWidth().height(190.dp)) {
                com.moss.lens.ProductShot(
                    Modifier.fillMaxSize(),
                    tileColor = p.cardRaised,
                    overlay = if (p.dark) p.ground.copy(alpha = 0.62f) else null,
                )
                if (s.hudPreview != null && linked) {
                    Image(
                        bitmap = s.hudPreview!!.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 14.dp, end = 14.dp)
                            .size(width = 96.dp, height = 39.dp)
                            .clip(RoundedCornerShape(4.dp)),
                    )
                }
            }
            // 文字放在图下面而不是压在图里：压在白色棚拍上，浅色主题靠全息遮罩才勉强可读，深色主题直接糊掉。
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 14.dp)) {
                Text(
                    snapshot.settings.optString("deviceName").ifBlank { model.deviceName },
                    style = MaterialTheme.typography.titleMedium,
                    color = p.ink,
                )
                Text(
                    snapshot.settings.optString("firmwareVersion").takeIf { it.isNotBlank() }?.let { "固件 $it" }
                        ?: if (linked) "点按断开" else "点按连接",
                    style = MaterialTheme.typography.bodySmall,
                    color = p.inkFaint,
                )
            }
        }

        // 明确的主按钮。整张产品图也点得动，但藏起来的点击区不是交互，没人会去摸它。
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            when (s.glasses.link.phase) {
                LinkPhase.FULL -> WideButton(
                    text = "断开连接",
                    filled = false,
                    onClick = { model.attempt { model.service().disconnect() } },
                )
                LinkPhase.SCANNING -> WideButton(
                    text = "正在扫描…",
                    filled = false,
                    enabled = false,
                    onClick = {},
                )
                LinkPhase.CONNECTING -> WideButton(
                    text = "正在连接…",
                    filled = false,
                    enabled = false,
                    onClick = {},
                )
                else -> WideButton(text = "连接眼镜", filled = true, onClick = onConnect)
            }
        }

        // 扫描到的设备。没有这一块，扫描跑满 12 秒后无提示结束，用户没有任何办法选中眼镜。
        if (!linked && devices.isNotEmpty()) {
            val p2 = p
            SoftCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), padding = 10.dp) {
                Text("找到 ${devices.size} 台眼镜，点一台连接", style = MaterialTheme.typography.labelMedium, color = p2.inkSoft)
                devices.forEach { device ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onPickDevice(device, false) }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Outlined.Bluetooth,
                            null,
                            tint = p2.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.size(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(device.name, style = MaterialTheme.typography.bodyMedium, color = p2.ink)
                            Text(device.bluetooth.address, style = MaterialTheme.typography.labelSmall, color = p2.inkFaint)
                        }
                        Text("连接", style = MaterialTheme.typography.labelMedium, color = p2.primary)
                    }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietPill(if (s.glasslyActive || s.mirrorActive) "停止镜屏" else "开启镜屏", onClick = onToggleMirror, enabled = linked)
            Spacer(Modifier.weight(1f))
            Text(
                when (s.glasses.link.phase) {
                    LinkPhase.FULL -> when {
                        s.glasslyActive -> "像素镜屏 · 540×220"
                        s.mirrorActive -> "网格镜屏 · 原厂字幕页"
                        else -> "镜屏关闭中"
                    }
                    LinkPhase.CONNECTING -> "正在建立连接…"
                    else -> "请确认眼镜已开机并靠近手机"
                },
                style = MaterialTheme.typography.labelSmall,
                color = p.inkFaint,
            )
        }

        Spacer(Modifier.height(8.dp))
        Box(Modifier.padding(horizontal = 22.dp)) {
            QuietPill(
                if (s.glassesAppsAnswering) "关闭通道应答" else "开启通道应答",
                onClick = onToggleAppsAnswer,
                enabled = linked,
            )
        }

        // ── 连接信息 ──────────────────────────────────────────────────────────
        if (linked && snapshot.loaded) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.padding(horizontal = 16.dp)) {
                SoftCard(padding = 14.dp) {
                    val battery = snapshot.status.deviceInt("battery")
                    val charging = snapshot.status.deviceFlag("isCharging")
                    val version = snapshot.settings.optString("firmwareVersion")
                    if (battery != null) {
                        InfoRow(
                            "电量",
                            "$battery%" + when (charging) {
                                true -> " · 充电中"
                                false -> ""
                                null -> ""
                            },
                        )
                    }
                    if (version.isNotBlank()) InfoRow("固件", version)
                    // 0x06: the seven mini-programs live on the device, not in this App — read
                    // them back instead of assuming the stock launcher is gone.
                    InfoRow("内置程序", s.glassesApps)
                    InfoRow(
                        "通道应答",
                        if (s.glassesAppsAnswering) "已开启 · 回 {\"type\":2}" else "关闭 · 眼镜每次连接最多重试 6 次",
                    )
                    InfoRow("连接", if (s.glasses.link.phase == LinkPhase.FULL) "已连接" else "—", valueTint = p.ok)
                }
            }
        }

        // ── 亮度 ─────────────────────────────────────────────────────────────
        Spacer(Modifier.height(18.dp))
        Box(Modifier.padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth()) {
                SectionHeader("显示亮度", if (editable) "松手后写入眼镜 · 1–17" else "连接眼镜后可调")
                SoftCard(padding = 14.dp) {
                    val current = snapshot.status.deviceInt("brightness")
                    if (current == null) {
                        Text(
                            if (linked) "等待眼镜回报亮度…" else "尚未读到亮度值 · 连接后自动读取",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkFaint,
                        )
                    } else {
                        var value by remember(current) { mutableIntStateOf(current) }
                        var pending by remember { mutableStateOf<Int?>(null) }
                        // One write per gesture: a 300 ms quiet period folds the drag into a single frame.
                        LaunchedEffect(pending) {
                            val target = pending ?: return@LaunchedEffect
                            delay(300)
                            if (target != current) model.attempt { model.service().deviceSettings.brightness(target) }
                            pending = null
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("亮度", style = MaterialTheme.typography.bodyMedium, color = p.inkSoft, modifier = Modifier.weight(1f))
                            Text(
                                "$value / 17",
                                style = MaterialTheme.typography.titleMedium,
                                color = p.primary,
                            )
                        }
                        Slider(
                            value = value.toFloat(),
                            onValueChange = { value = it.toInt().coerceIn(1, 17) },
                            onValueChangeFinished = { pending = value },
                            valueRange = 1f..17f,
                            steps = 15,
                            enabled = editable,
                            colors = SliderDefaults.colors(
                                thumbColor = p.primary,
                                activeTrackColor = p.primary,
                                inactiveTrackColor = p.hairline,
                                disabledThumbColor = p.inkFaint,
                                disabledActiveTrackColor = p.hairline,
                                disabledInactiveTrackColor = p.hairline,
                            ),
                        )
                        snapshot.status.deviceFlag("automaticBrightness")?.let {
                            Text(
                                "自动亮度：${if (it) "开启" else "关闭"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = p.inkFaint,
                            )
                        }
                    }
                }
            }
        }

        // ── 画面 ─────────────────────────────────────────────────────────────
        val display = snapshot.settings.optJSONObject("displayConfig")
        val currentHeight = display?.deviceInt("height")
        val currentDistance = display?.deviceInt("distance")
        if (currentHeight != null && currentDistance != null) {
            Spacer(Modifier.height(18.dp))
            Box(Modifier.padding(horizontal = 16.dp)) {
                Column {
                    SectionHeader("画面位置", "视野高度决定字幕落在哪一行，距离决定它离眼睛多远")
                    SoftCard {
                        var height by remember(currentHeight) { mutableIntStateOf(currentHeight) }
                        var distance by remember(currentDistance) { mutableIntStateOf(currentDistance) }
                        val dirty = height != currentHeight || distance != currentDistance
                        InfoRow("视野高度", "$height / 6")
                        Slider(
                            value = height.toFloat(),
                            onValueChange = { height = it.toInt().coerceIn(1, 6) },
                            valueRange = 1f..6f,
                            steps = 4,
                            enabled = editable,
                            colors = SliderDefaults.colors(
                                thumbColor = p.primary,
                                activeTrackColor = p.primary,
                                inactiveTrackColor = p.hairline,
                            ),
                        )
                        InfoRow("视野距离", "$distance / 3")
                        Slider(
                            value = distance.toFloat(),
                            onValueChange = { distance = it.toInt().coerceIn(1, 3) },
                            valueRange = 1f..3f,
                            steps = 1,
                            enabled = editable,
                            colors = SliderDefaults.colors(
                                thumbColor = p.primary,
                                activeTrackColor = p.primary,
                                inactiveTrackColor = p.hairline,
                            ),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            PrimaryPill("应用", onClick = { model.attempt { model.service().deviceSettings.display(height, distance) } }, enabled = editable && dirty)
                        }
                    }
                }
            }
        } else {
            Spacer(Modifier.height(18.dp))
            Box(Modifier.padding(horizontal = 16.dp)) {
                Column {
                    SectionHeader(
                        "画面位置",
                        if (linked) "眼镜尚未上报画面参数，稍后再看" else "连接眼镜后读取视野高度与距离",
                    )
                    SoftCard(padding = 14.dp) {
                        Text(
                            if (linked) "正在等待眼镜回报 displayConfig…" else "连接后可调，写入后由眼镜回读确认",
                            style = MaterialTheme.typography.bodySmall,
                            color = p.inkFaint,
                        )
                    }
                }
            }
        }

        // ── 宫格 ─────────────────────────────────────────────────────────────
        Spacer(Modifier.height(20.dp))
        Box(Modifier.padding(horizontal = 16.dp)) {
            Column {
                SectionHeader("模块", "八格固定；固件侧还没接的会标「待接」")
                ModuleGrid(model = model, onOpenModules = onOpenModules)
            }
        }

        // ── 设备设置入口 ─────────────────────────────────────────────────────
        Spacer(Modifier.height(16.dp))
        SoftCard(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            onClick = onOpenDeviceSettings,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Tune, null, tint = p.primary)
                Spacer(Modifier.size(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("眼镜设置", style = MaterialTheme.typography.titleMedium, color = p.ink)
                    Text("亮度、睡眠、头控、旋钮、语言、隐私", style = MaterialTheme.typography.bodySmall, color = p.inkFaint)
                }
                Icon(Icons.Outlined.ChevronRight, null, tint = p.inkFaint)
            }
        }
    }
}

private data class ModuleEntry(
    val icon: ImageVector,
    val label: String,
    /** 已接通的工具名，走和 MCP 同一条 [com.moss.lens.BridgeService.runTool]；null 表示固件侧还没接。 */
    val tool: String? = null,
)

/**
 * 八格，且只有这八格：导航 / 全天智记 / AI笔记 / 录音 / 实时翻译 / 天气 / 通知 / 音乐。
 *
 * 这份名单是冻结的（Phase1 #22），不是随手挑的：提词器相关的一切都不许出现在这里——那条线
 * 一碰就会牵到固件里不该动的东西；日程、邮件归「更多模块」，不在 HUD 入口里跟这八项抢位置。
 *
 * 名单冻结不等于八项全通。已接的项点一下就走真实工具（和 MCP 同一个 runTool），没接的项
 * 标「待接」并把人送去「更多模块」看它到底缺什么——比做一个点了没反应的假按钮诚实。
 */
@Composable
private fun ModuleGrid(model: AppModel, onOpenModules: () -> Unit) {
    val p = LocalMonet.current
    var busy by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val entries = listOf(
        ModuleEntry(Icons.Outlined.Navigation, "导航", "nav_current"),
        ModuleEntry(Icons.Outlined.AutoAwesome, "全天智记"),
        ModuleEntry(Icons.Outlined.MenuBook, "AI笔记"),
        ModuleEntry(Icons.Outlined.Mic, "录音"),
        ModuleEntry(Icons.Outlined.Translate, "实时翻译"),
        ModuleEntry(Icons.Outlined.WbSunny, "天气", "weather_now"),
        ModuleEntry(Icons.Outlined.NotificationsActive, "通知", "notify_recent"),
        ModuleEntry(Icons.Outlined.MusicNote, "音乐", "lyrics_current"),
    )

    fun launch(entry: ModuleEntry) {
        val tool = entry.tool ?: return onOpenModules()
        if (busy.isNotBlank()) return
        busy = entry.label
        note = "正在读取${entry.label}…"
        // 服务只在点击时碰，组合期一律不碰——冷启动时服务还没绑好，组合期取 service 会直接崩。
        model.attempt {
            model.service().runTool(tool, org.json.JSONObject()) { r ->
                busy = ""
                note = r.fold(
                    { "${entry.label} · " + summarize(tool, it) },
                    { "${entry.label} 失败：${it.message}" },
                )
            }
        }
    }

    Column {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            entries.chunked(4).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { entry ->
                        ModuleTile(
                            entry,
                            modifier = Modifier.weight(1f),
                            onClick = { launch(entry) },
                        )
                    }
                }
            }
        }
        if (note.isNotBlank()) {
            Text(
                note,
                style = MaterialTheme.typography.labelSmall,
                color = if (note.contains("失败")) p.warn else p.inkFaint,
                modifier = Modifier.padding(top = 8.dp, start = 2.dp),
            )
        }
    }
}

/**
 * 工具返回的是给模型看的 JSON，直接甩到屏上等于把内部结构给用户看。这里逐个翻成人话，
 * 没东西可说的时候就说没东西，不拿 `{}` 充数。
 */
private fun summarize(tool: String, r: org.json.JSONObject): String {
    fun brief(s: String, max: Int = 40): String = if (s.length <= max) s else s.take(max) + "…"
    return when (tool) {
        "nav_current" -> {
            val status = r.optString("status", "IDLE")
            if (status.equals("IDLE", true)) "当前没有导航"
            else listOf(
                r.optString("action"),
                r.optString("road"),
                r.optString("distance"),
            ).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "导航中" }
        }
        "lyrics_current" -> {
            val song = r.optString("song")
            val line = r.optString("line")
            when {
                song.isBlank() && line.isBlank() -> "当前没有在放音乐"
                line.isBlank() -> "《$song》" + r.optString("artist").let { if (it.isBlank()) "" else " · $it" }
                else -> "《$song》" + brief(line, 24)
            }
        }
        "weather_now" -> {
            val temp = r.optDouble("temperature", Double.NaN)
            val des = r.optString("description")
            val loc = r.optString("location")
            listOf(
                if (temp.isNaN()) "" else "${temp.toInt()}${r.optString("unit", "°C")}",
                des,
                loc,
            ).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "没拿到天气" }
        }
        "notify_recent" -> {
            val count = r.optInt("count", 0)
            if (count == 0) "最近没有新通知" else "最近 $count 条 · " + brief(r.optString("line"), 40)
        }
        else -> brief(r.toString(), 80)
    }
}

@Composable
private fun ModuleTile(entry: ModuleEntry, modifier: Modifier, onClick: () -> Unit) {
    val p = LocalMonet.current
    val ready = entry.tool != null
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(p.card)
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(entry.icon, entry.label, tint = if (ready) p.primary else p.inkFaint)
        Text(
            entry.label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = if (ready) p.ink else p.inkSoft,
        )
        if (!ready) {
            Text("待接", style = MaterialTheme.typography.labelSmall, color = p.inkFaint)
        }
    }
}
/** 主操作按钮：整宽、胶囊形，一屏只允许有一个。 */
@Composable
private fun WideButton(text: String, filled: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val p = LocalMonet.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(RoundedCornerShape(100.dp))
            .background(
                when {
                    !enabled -> p.hairline
                    filled -> p.primary
                    else -> p.cardRaised
                }
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelLarge,
            color = when {
                !enabled -> p.inkFaint
                filled -> p.onPrimary
                else -> p.ink
            },
        )
    }
}