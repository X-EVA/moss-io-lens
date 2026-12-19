// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui.pages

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
import androidx.compose.material.icons.outlined.Bluetooth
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
import com.openrayneo.android.AppModel
import com.openrayneo.android.LinkPhase
import com.openrayneo.android.deviceFlag
import com.openrayneo.android.deviceInt
import com.openrayneo.android.newui.kit.InfoRow
import com.openrayneo.android.newui.kit.PillTone
import com.openrayneo.android.newui.kit.PrimaryPill
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SectionHeader
import com.openrayneo.android.newui.kit.SoftCard
import com.openrayneo.android.newui.kit.StatusPill
import com.openrayneo.android.newui.theme.LocalMonet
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
    onOpenDeviceSettings: () -> Unit,
    onOpenModules: () -> Unit,
    devices: List<com.openrayneo.android.RayneoConnection.Device> = emptyList(),
    onPickDevice: (com.openrayneo.android.RayneoConnection.Device, Boolean) -> Unit = { _, _ -> },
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
                com.openrayneo.android.ProductShot(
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
            QuietPill(if (s.mirrorActive) "停止镜屏" else "开启镜屏", onClick = onToggleMirror, enabled = linked)
            Spacer(Modifier.weight(1f))
            Text(
                when (s.glasses.link.phase) {
                    LinkPhase.FULL -> if (s.mirrorActive) "镜屏正在占用画面" else "镜屏关闭中"
                    LinkPhase.CONNECTING -> "正在建立连接…"
                    else -> "请确认眼镜已开机并靠近手机"
                },
                style = MaterialTheme.typography.labelSmall,
                color = p.inkFaint,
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
                SectionHeader("模块", "只放进已经能跑的东西；还没通的排在「更多」里")
                ModuleGrid(onOpenDeviceSettings = onOpenDeviceSettings, onOpenModules = onOpenModules)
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

private data class ModuleEntry(val icon: ImageVector, val label: String)

/**
 * Eight entries, no more: a grid you have to scan is worse than a list. Anything not wired to a real
 * capability sits in「更多」rather than pretending to be a button.
 */
@Composable
private fun ModuleGrid(onOpenDeviceSettings: () -> Unit, onOpenModules: () -> Unit) {
    val entries = listOf(
        ModuleEntry(Icons.Outlined.Subtitles, "提词"),
        ModuleEntry(Icons.Outlined.Translate, "翻译"),
        ModuleEntry(Icons.Outlined.Map, "导览"),
        ModuleEntry(Icons.Outlined.PhotoCamera, "相机"),
        ModuleEntry(Icons.Outlined.MusicNote, "音乐"),
        ModuleEntry(Icons.Outlined.CalendarMonth, "日程"),
        ModuleEntry(Icons.Outlined.Tune, "设备"),
        ModuleEntry(Icons.Outlined.MoreHoriz, "更多"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { entry ->
                    ModuleTile(
                        entry,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            when (entry.label) {
                                "设备" -> onOpenDeviceSettings()
                                else -> onOpenModules()
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ModuleTile(entry: ModuleEntry, modifier: Modifier, onClick: () -> Unit) {
    val p = LocalMonet.current
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(p.card)
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(entry.icon, entry.label, tint = p.primary)
        Text(
            entry.label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
            color = p.ink,
        )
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