// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.newui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openrayneo.android.newui.kit.QuietPill
import com.openrayneo.android.newui.kit.SubPageHeader
import com.openrayneo.android.AppModel
import com.openrayneo.android.BuildConfig
import com.openrayneo.android.LinkPhase
import com.openrayneo.android.MossCaps
import com.openrayneo.android.deviceFlag
import com.openrayneo.android.deviceInt

/** Moss-styled mirror of the glasses' official device settings (display, wake, controls, voice, units). */
@Composable
internal fun DeviceSettingsScreen(model: AppModel, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val snapshot = model.state.deviceSettings
    val connected = model.state.glasses.link.phase == LinkPhase.FULL
    val editable = connected && snapshot.loaded && !snapshot.busy
    val status = snapshot.status
    val settings = snapshot.settings
    val ds = model.service().deviceSettings

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SubPageHeader(
            title = "眼镜设置",
            subtitle = if (connected) "亮度、画面、唤醒、头控、旋钮、语言、隐私" else "请先在眼镜页连接眼镜",
            onBack = onBack,
            action = {
                QuietPill(
                    "读取",
                    onClick = { model.attempt { ds.refresh() } },
                    enabled = connected && !snapshot.busy,
                )
            },
        )
        if (snapshot.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
        // 「未连接」已经写在顶栏副标题上，这里不再重复一遍；只在连接后有时才占用正文。
        if (connected && snapshot.notice.isNotBlank()) {
            Text(
                snapshot.notice,
                style = MaterialTheme.typography.bodySmall,
                color = LensColors.TextMuted,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        val moss = model.state.mossFirmware
        // 未连接时整页只剩一张版本卡，底下大片空白会让人以为页面没加载完。
        // 用一张卡把「连上之后能看到什么」说清楚，并且不给假按钮。
        if (!connected) {
            LensCard {
                Text("连上眼镜后这里会有", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                listOf(
                    "亮度：1–17 档，松手才下发",
                    "画面：视野高度 1–6 档、距离 1–3 档，写入后回读确认",
                    "唤醒：语音唤醒开关、唤醒词、抬头唤醒",
                    "操作：头控、旋钮、屏幕方向",
                    "其他：语言、单位、隐私、自动休眠",
                ).forEach {
                    Text("· $it", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "现在只读得到本机 App 版本，眼镜那边一项都读不到。",
                    style = MaterialTheme.typography.bodySmall,
                    color = LensColors.TextFaint,
                )
            }
        }
        LensCard {
            Text("版本与扩展", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text("本软件 Moss ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(4.dp))
            when {
                moss.busy -> Text("Moss 固件扩展：检测中…", style = MaterialTheme.typography.bodySmall, color = LensColors.Accent)
                !connected -> Text("Moss 固件扩展：眼镜未连接", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                !moss.checked -> Text("Moss 固件扩展：等待检测", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                moss.found -> {
                    val version = if (moss.firmwareVersion.isNotBlank()) " · ${moss.firmwareVersion}" else ""
                    Text("Moss 固件：${moss.edition}$version", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    if (moss.protocolVersion > 0) Text("扩展协议 v${moss.protocolVersion}", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    if (moss.build.isNotBlank()) Text("构建 ${moss.build}", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    val caps = MossCaps.labels(moss.capabilities)
                    val capText = when {
                        caps.isNotEmpty() -> caps.joinToString(" / ")
                        moss.legacyStage1 -> "阶段 1 探针"
                        else -> "基础协议"
                    }
                    Text("能力：$capText", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                }
                else -> Text("Moss 固件扩展：未检测到（原厂固件）", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
            }
            if (moss.notice.isNotBlank()) {
                Text(moss.notice, style = MaterialTheme.typography.bodySmall, color = LensColors.TextFaint)
            }
            Row {
                Spacer(Modifier.weight(1f))
                ApplyButton("检测扩展", enabled = connected && !moss.busy) {
                    model.attempt { model.service().refreshMossFirmware() }
                }
            }
        }

        if (snapshot.loaded) {
            LensCard {
                Text("设备信息", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(status.optString("deviceName").ifBlank { model.deviceName }, style = MaterialTheme.typography.bodyMedium)
                settings.optString("firmwareVersion").takeIf { it.isNotBlank() }?.let {
                    Text("固件 $it", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                }
                status.deviceInt("battery")?.let { Text("电量 $it%", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted) }
                status.deviceFlag("isCharging")?.let {
                    Text(if (it) "正在充电" else "未充电", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                }
            }

            status.deviceInt("brightness")?.let { current ->
                var value by remember(current) { mutableIntStateOf(current) }
                LensCard {
                    Text("显示亮度", style = MaterialTheme.typography.titleMedium)
                    Text("亮度 $value / 17", style = MaterialTheme.typography.bodySmall, color = LensColors.Accent)
                    Slider(value.toFloat(), { value = it.toInt() }, valueRange = 1f..17f, steps = 15, enabled = editable)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        status.deviceFlag("automaticBrightness")?.let {
                            Text("自动亮度：${if (it) "开启" else "关闭"}", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted, modifier = Modifier.weight(1f))
                        }
                        ApplyButton("应用亮度", enabled = editable) { model.attempt { ds.brightness(value) } }
                    }
                }
            }

            val display = settings.optJSONObject("displayConfig")
            val currentHeight = display?.deviceInt("height")
            val currentDistance = display?.deviceInt("distance")
            if (currentHeight != null && currentDistance != null) {
                var height by remember(currentHeight) { mutableIntStateOf(currentHeight) }
                var distance by remember(currentDistance) { mutableIntStateOf(currentDistance) }
                LensCard {
                    Text("显示位置", style = MaterialTheme.typography.titleMedium)
                    Text("视野高度 $height / 6", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    Slider(height.toFloat(), { height = it.toInt() }, valueRange = 1f..6f, steps = 4, enabled = editable)
                    Text("视野距离 $distance / 3", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                    Slider(distance.toFloat(), { distance = it.toInt() }, valueRange = 1f..3f, steps = 1, enabled = editable)
                    Row { Spacer(Modifier.weight(1f)); ApplyButton("应用显示位置", enabled = editable) { model.attempt { ds.display(height, distance) } } }
                }
            }

            settings.deviceInt("autoLockTime")?.let { current ->
                var value by remember(current) { mutableIntStateOf(current) }
                val opts = listOf(5, 10, 15, 25, 40, 60, 120)
                LensCard {
                    Text("自动休眠", style = MaterialTheme.typography.titleMedium)
                    ChipRow(opts.map { it to "$it 秒" }, value, editable) { value = it }
                    Row { Spacer(Modifier.weight(1f)); ApplyButton("应用休眠时间", enabled = editable && value in opts) { model.attempt { ds.autoLock(value) } } }
                }
            }

            settings.optJSONObject("wakeupConfig")?.let { wake ->
                val cur = wake.deviceFlag("headupSwitch"); val curAngle = wake.deviceInt("headupDegree"); val curCrown = wake.deviceInt("crownSwitch")
                if (cur != null && curAngle != null && curCrown != null) {
                    var enabled by remember(cur) { mutableStateOf(cur) }
                    var angle by remember(curAngle) { mutableIntStateOf(curAngle) }
                    var crown by remember(curCrown) { mutableIntStateOf(curCrown) }
                    LensCard {
                        Text("抬头显示", style = MaterialTheme.typography.titleMedium)
                        ToggleRow("抬头唤醒屏幕", enabled, editable) { enabled = it }
                        Text("抬头角度 $angle°", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        Slider(angle.toFloat(), { angle = it.toInt() }, valueRange = 0f..90f, enabled = editable)
                        Text("息屏互动", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(0 to "关闭", 1 to "陀螺仪", 2 to "戳一戳", 3 to "弹珠"), crown, editable) { crown = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用唤醒设置", enabled = editable) { model.attempt { ds.wakeup(enabled, angle, crown) } } }
                    }
                }
            }

            settings.optJSONObject("headGestures")?.let { head ->
                val curEnabled = head.deviceFlag("enabled"); val curMode = head.deviceInt("mode")
                if (curEnabled != null && curMode != null) {
                    var enabled by remember(curEnabled) { mutableStateOf(curEnabled) }
                    var mode by remember(curMode) { mutableIntStateOf(curMode) }
                    LensCard {
                        Text("头控", style = MaterialTheme.typography.titleMedium)
                        ToggleRow("允许头部控制", enabled, editable) { enabled = it }
                        ChipRow(listOf(0 to "模式 0", 1 to "模式 1"), mode, editable) { mode = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用头控", enabled = editable) { model.attempt { ds.headGestures(enabled, mode) } } }
                    }
                }
            }

            settings.optJSONObject("crownConfig")?.let { crown ->
                val curD = crown.deviceInt("direction"); val curDouble = crown.deviceInt("double"); val curLong = crown.deviceInt("longPress")
                if (curD != null && curDouble != null && curLong != null) {
                    var direction by remember(curD) { mutableIntStateOf(curD) }
                    var double by remember(curDouble) { mutableIntStateOf(curDouble) }
                    var long by remember(curLong) { mutableIntStateOf(curLong) }
                    val choices = listOf(0 to "助手", 1 to "首页", 2 to "勿扰", 3 to "录音", 4 to "字幕", 5 to "提词", 6 to "全天智记", 7 to "无", 8 to "待办", 9 to "实时提示")
                    LensCard {
                        Text("旋钮操作", style = MaterialTheme.typography.titleMedium)
                        Text("方向", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(0 to "方向 0", 1 to "方向 1"), direction, editable) { direction = it }
                        Text("双击", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(choices, double, editable) { double = it }
                        Text("长按", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(choices.filter { it.first != 6 }, long, editable) { long = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用旋钮操作", enabled = editable) { model.attempt { ds.crown(direction, double, long) } } }
                    }
                }
            }

            settings.optJSONObject("voiceAssistantConfig")?.let { vac ->
                val curEnabled = vac.deviceFlag("voiceWakeup"); val curWord = vac.deviceInt("wakeupWord")
                if (curEnabled != null || curWord != null) {
                    var enabled by remember(curEnabled) { mutableStateOf(curEnabled ?: true) }
                    var word by remember(curWord) { mutableIntStateOf(curWord ?: 1) }
                    LensCard {
                        Text("语音助手", style = MaterialTheme.typography.titleMedium)
                        if (curEnabled != null) {
                            ToggleRow("允许语音唤醒", enabled, editable) { enabled = it }
                            Row { Spacer(Modifier.weight(1f)); ApplyButton("应用语音唤醒", enabled = editable) { model.attempt { ds.voiceWake(enabled) } } }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text("唤醒词", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(1 to "小雷小雷", 2 to "OK RayNeo"), word, editable) { word = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用唤醒词", enabled = editable && word in 1..2) { model.attempt { ds.wakeWord(word) } } }
                    }
                }
            }

            settings.optJSONArray("supportedLanguages")?.let { languages ->
                val choices = (0 until languages.length()).map { languages.getString(it) }
                var language by remember(settings.optString("currentLang")) { mutableStateOf(settings.optString("currentLang")) }
                if (choices.isNotEmpty() && language.isNotBlank()) {
                    LensCard {
                        Text("系统语言", style = MaterialTheme.typography.titleMedium)
                        ChipRow(choices.map { it to it }, language, editable) { language = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用语言", enabled = editable) { model.applyGlassesLanguage(language) } }
                    }
                }
            }

            settings.optJSONObject("privacyConfig")?.let { privacy ->
                val labels = linkedMapOf("mic_switch" to "眼镜麦克风", "led_light" to "指示灯", "led_auto_light" to "指示灯自动亮度", "log_switch" to "设备日志")
                val values = remember(privacy.toString()) { mutableStateMapOf<String, Boolean>().apply { labels.keys.forEach { key -> privacy.deviceFlag(key)?.let { put(key, it) } } } }
                if (values.isNotEmpty()) {
                    LensCard {
                        Text("隐私与硬件", style = MaterialTheme.typography.titleMedium)
                        labels.forEach { (key, label) -> values[key]?.let { v -> ToggleRow(label, v, editable) { values[key] = it } } }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用隐私设置", enabled = editable) { model.attempt { ds.privacy(values.toMap()) } } }
                    }
                }
            }

            settings.optJSONObject("systemUnitsConfig")?.let { units ->
                val curTime = units.deviceInt("time_format"); val curTemp = units.deviceInt("temp_unit"); val curMeasure = units.deviceInt("measurement")
                if (curTime != null && curTemp != null && curMeasure != null) {
                    var time by remember(curTime) { mutableIntStateOf(curTime) }
                    var temp by remember(curTemp) { mutableIntStateOf(curTemp) }
                    var measure by remember(curMeasure) { mutableIntStateOf(curMeasure) }
                    LensCard {
                        Text("时间与单位", style = MaterialTheme.typography.titleMedium)
                        Text("时间", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(1 to "24 小时制", 2 to "12 小时制"), time, editable) { time = it }
                        Text("温度", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(1 to "摄氏度 °C", 2 to "华氏度 °F"), temp, editable) { temp = it }
                        Text("计量", style = MaterialTheme.typography.bodySmall, color = LensColors.TextMuted)
                        ChipRow(listOf(1 to "公制", 2 to "英制"), measure, editable) { measure = it }
                        Row { Spacer(Modifier.weight(1f)); ApplyButton("应用时间与单位", enabled = editable) { model.attempt { ds.units(time, temp, measure) } } }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ApplyButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, enabled = enabled) {
        Text(label, color = if (enabled) LensColors.Accent else LensColors.TextFaint)
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun ChipRow(options: List<Pair<Int, String>>, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (id, label) ->
            FilterChip(selected = selected == id, onClick = { onSelect(id) }, label = { Text(label) }, enabled = enabled)
        }
    }
}

@Composable
private fun ChipRow(options: List<Pair<String, String>>, selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (id, label) ->
            FilterChip(selected = selected == id, onClick = { onSelect(id) }, label = { Text(label) }, enabled = enabled)
        }
    }
}