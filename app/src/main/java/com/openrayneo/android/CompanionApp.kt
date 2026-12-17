// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.BluetoothSearching
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionApp(model: AppModel, actions: UiActions) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var route by rememberSaveable { mutableStateOf("") }
    var devices by rememberSaveable { mutableStateOf(false) }
    var sources by rememberSaveable { mutableStateOf(false) }
    val snackbars = remember { SnackbarHostState() }
    val pages = rememberSaveableStateHolder()
    val s = model.state
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    BackHandler(
        enabled =
            !devices &&
                !sources &&
                (route.isNotEmpty() || model.onboarding && model.onboardingStep > 0 || tab != 0)
    ) {
        if (route.isNotEmpty())
            route =
                if (route in listOf("model", "computer", "diagnostics", "voice-settings", "voice-profiles", "device-settings", "content", "teleprompter", "agent-api") && !model.onboarding)
                    "settings"
                else ""
        else if (model.onboarding) model.step(model.onboardingStep - 1) else tab = 0
    }
    LaunchedEffect(model.notice) {
        model.notice?.let {
            model.notice = null
            snackbars.showSnackbar(it)
        }
    }
    Scaffold(
        topBar = {
            if (!model.onboarding || route.isNotEmpty())
                TopAppBar(
                    title = {
                        Text(
                            style =
                                if (route.isEmpty()) MaterialTheme.typography.headlineSmall
                                else MaterialTheme.typography.titleLarge,
                            text = when (route) {
                                "settings" -> L("设置", "Settings")
                                "model" -> L("手机模型", "Phone Model")
                                "computer" -> L("电脑连接", "Desktop Link")
                                "diagnostics" -> L("设备与诊断", "Device & Diagnostics")
                                "voice-settings" -> L("语音与提示词", "Voice & Prompts")
                                "voice-profiles" -> L("声音与人物", "Voice & Speakers")
                                "device-settings" -> L("眼镜设置", "Glasses Settings")
                                "content" -> L("首页与内容", "Home & Content")
                                "teleprompter" -> L("提词资料", "Teleprompter")
                                "agent-api" -> L("DSH Go 与外部 Agent", "DSH Go & Agents")
                                else -> listOf("OpenRayneo", L("导航", "Navigation"), L("助手", "Assistant"), L("记录", "Records"))[tab]
                            }
                        )
                    },
                    navigationIcon = {
                        if (route.isNotEmpty())
                            IconButton(
                                onClick = {
                                    route =
                                        if (route == "settings" || model.onboarding) ""
                                        else "settings"
                                }
                            ) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, L("返回", "Back"))
                            }
                    },
                    actions = {
                        if (route.isEmpty()) {
                            if (s.glasses.link.phase == LinkPhase.FULL && tab != 0) StatusPill(L("已连接", "Connected"))
                            IconButton(onClick = { route = "settings" }) {
                                Icon(Icons.Outlined.Settings, L("设置", "Settings"))
                            }
                        }
                    },
                    colors =
                        TopAppBarDefaults.topAppBarColors(
                            containerColor = tokens.pageBackground,
                            scrolledContainerColor = tokens.pageBackground,
                        ),
                )
        },
        bottomBar = {
            if (route.isEmpty() && !model.onboarding && !keyboardVisible)
                Column {
                HorizontalDivider(color = tokens.activityBarBorder)
                NavigationBar(
                    containerColor = tokens.activityBarBackground,
                    tonalElevation = 0.dp,
                ) {
                    val icons =
                        listOf(
                            Icons.Outlined.Visibility,
                            Icons.Outlined.NearMe,
                            Icons.AutoMirrored.Outlined.Chat,
                            Icons.Outlined.FolderOpen,
                        )
                    listOf(
                        L("眼镜", "Glasses"),
                        L("导航", "Nav"),
                        L("助手", "Assistant"),
                        L("记录", "Records"),
                    ).forEachIndexed { index, title ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            colors =
                                NavigationBarItemDefaults.colors(
                                    indicatorColor = tokens.activityBarActiveBackground,
                                    selectedIconColor = tokens.activityBarActiveForeground,
                                    selectedTextColor = tokens.activityBarActiveLabelForeground,
                                    unselectedIconColor = tokens.activityBarInactiveForeground,
                                    unselectedTextColor = tokens.activityBarInactiveForeground,
                                ),
                            icon = {
                                BadgedBox(
                                    badge = {
                                        if (index == 2 && s.approvals.isNotEmpty())
                                            Badge { Text(s.approvals.size.toString()) }
                                    }
                                ) {
                                    Icon(icons[index], null)
                                }
                            },
                            label = { Text(title) },
                        )
                    }
                }
                }
        },
        snackbarHost = { SnackbarHost(snackbars) },
        containerColor = tokens.pageBackground,
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when (route) {
                "settings" ->
                    SettingsScreen(
                        model,
                        actions,
                        { route = it },
                        {
                            model.replaySetup()
                            route = ""
                        },
                    )
                "model",
                "computer" -> ConfigurationScreen(model, route == "model", actions.importConfig)
                "diagnostics" -> DiagnosticsScreen(model, actions)
                "voice-settings" -> VoiceSettingsScreen(model, actions)
                "voice-profiles" -> VoiceProfilesScreen(model)
                "device-settings" -> GlassesSettingsScreen(model)
                "content" -> CompanionContentScreen(model)
                "teleprompter" -> TeleprompterScreen(model)
                "agent-api" -> AgentServerScreen(model, actions.bluetoothPermission)
                else ->
                    if (model.onboarding)
                        OnboardingScreen(model, actions, { devices = true }, { route = it })
                    else
                        pages.SaveableStateProvider(tab) {
                            when (tab) {
                                0 ->
                                    GlassesScreen(
                                        model,
                                        actions,
                                        { devices = true },
                                        { tab = it },
                                        { route = "device-settings" },
                                        { route = it },
                                    )
                                1 ->
                                    NavigationScreen(
                                        model,
                                        actions,
                                        { sources = true },
                                        { devices = true },
                                    )
                                2 -> AssistantScreen(model, actions, { route = it })
                                else -> ConversationScreen(model, actions, { route = it })
                            }
                        }
            }
        }
    }
    if (devices)
        ModalBottomSheet(onDismissRequest = { devices = false }) { DevicePicker(model, actions) }
    if (sources)
        ModalBottomSheet(onDismissRequest = { sources = false }) {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
                Text(L("导航通知来源", "Navigation Notification Source"), style = MaterialTheme.typography.headlineSmall)
                Note(L("选择包含转向和距离的通知。只有“正在导航”的消息无法提供方向。", "Select a notification containing turn direction and distance."), Modifier.padding(vertical = 12.dp))
                if (s.navigationEntries.isEmpty()) Note(L("还没有收到高德导航通知", "No navigation notifications received yet"))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(s.navigationEntries, key = { it.key }) { entry ->
                        OutlinedCard(
                            onClick = {
                                model.attempt {
                                    model.service().followNavigation(entry.key)
                                    sources = false
                                }
                            }
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    entry.title.ifBlank { "高德导航" },
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Note(entry.texts.filter { it != entry.title }.joinToString("\n"))
                                Text(
                                    if (
                                        entry.key == s.glasses.navigation.key &&
                                            s.glasses.navigation.enabled
                                    )
                                        "正在跟随"
                                    else "跟随这条通知",
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    model.error?.let { message ->
        AlertDialog(
            onDismissRequest = { model.error = null },
            title = { Text(L("操作提示", "Notice")) },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { model.error = null }) { Text(L("知道了", "OK")) } },
        )
    }
}

@Composable
private fun GlassesScreen(
    model: AppModel,
    actions: UiActions,
    connect: () -> Unit,
    navigate: (Int) -> Unit,
    diagnostics: () -> Unit,
    configure: (String) -> Unit,
) {
    val state = model.state.glasses
    val linked = state.link.phase == LinkPhase.FULL
    val reachable = linked || state.link.phase == LinkPhase.BLE_ONLY
    val busy =
        state.link.phase in
            setOf(LinkPhase.CONNECTING, LinkPhase.SCANNING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    LazyColumn(
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            ContentCard {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill(
                        if (linked) L("已连接 · 手机直连", "Connected · Direct")
                        else if (busy) L("正在连接", "Connecting")
                        else if (reachable) L("仅蓝牙低功耗", "BLE Only")
                        else L("未连接", "Disconnected"),
                        active = linked,
                    )
                    if (reachable)
                        TextButton(onClick = diagnostics) {
                            Text(L("管理", "Manage"))
                            Icon(Icons.Outlined.ChevronRight, null, Modifier.size(18.dp))
                        }
                }
                GlassesArtwork(
                    Modifier.fillMaxWidth().height(132.dp),
                    pose = state.link.phase.glassesPose(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(model.deviceName, style = MaterialTheme.typography.headlineSmall)
                    Note(if (linked) L("显示、收音与导航可以随时开启。", "Display, audio, and navigation are ready on demand.") else state.link.detail)
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
                if (!reachable)
                    ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.AutoMirrored.Outlined.BluetoothSearching, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (busy) L("查看连接进度", "View Connection Progress") else L("连接眼镜", "Connect Glasses"))
                    }
                if (reachable || busy) {
                    ToolOutlinedButton(
                        onClick = { model.attempt { model.service().disconnect() } },
                        enabled = !state.disconnecting && state.link.phase != LinkPhase.CLOSING,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (state.disconnecting) L("正在断开…", "Disconnecting…") else L("断开连接", "Disconnect"))
                    }
                    Note(L("断开会结束显示与收音、停止自动重连，并保留配对记录。随后可切换到其他设备连接。", "Disconnecting stops display, audio, and auto-reconnect while keeping pairing intact."))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ToolOutlinedButton(
                        onClick = { actions.switchOfficialApp(true) },
                        enabled = !model.switchingApps,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (model.switchingApps) L("切换中…", "Switching…") else L("切换官方 App", "Official RayNeo App"))
                    }
                    if (!reachable) {
                        ToolOutlinedButton(
                            onClick = { actions.switchOfficialApp(false) },
                            enabled = !model.switchingApps && !busy,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(L("一键回连眼镜", "Reconnect Glasses"))
                        }
                    }
                }
            }
        }
        item {
            val tiles =
                listOf(
                    Triple(L("导航", "Navigation"), Icons.Outlined.NearMe) { navigate(1) },
                    Triple(L("助手", "Assistant"), Icons.AutoMirrored.Outlined.Chat) { navigate(2) },
                    Triple(L("语音记录", "Voice Records"), Icons.Outlined.GraphicEq) { navigate(3) },
                    Triple(L("首页与内容", "Home & Content"), Icons.Outlined.Dashboard) { configure("content") },
                    Triple(L("提词稿库", "Teleprompter"), Icons.AutoMirrored.Outlined.Article) { configure("teleprompter") },
                    Triple(L("外部 Agent", "External Agents"), Icons.Outlined.Hub) { configure("agent-api") },
                )
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                tiles.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { (title, icon, click) ->
                            FeatureTile(title, icon, Modifier.weight(1f), click)
                        }
                    }
                }
            }
        }
        item { SectionLabel(L("眼镜画面", "Glasses Display")) }
        item { GlassesOutputPreview(state) }
        if (linked)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Note(state.displayDescription)
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ToolOutlinedButton(onClick = { navigate(1) }) { Text(L("导航", "Navigation")) }
                        ToolOutlinedButton(
                            onClick = { model.attempt { model.service().openStandby() } }
                        ) {
                            Text(L("实时提示", "Live Prompt"))
                        }
                        if (state.session?.mode == PageMode.PROMPT && state.session.phase == PagePhase.READY)
                            ToolOutlinedButton(onClick = { model.attempt { model.service().clearDisplay() } }) {
                                Text(L("清空屏幕", "Clear Display"))
                            }
                        if (state.intent is DisplayIntent.Answer)
                            ToolOutlinedButton(onClick = { model.attempt { model.service().dismissAnswer() } }) {
                                Text(L("结束眼镜回答", "Dismiss Answer"))
                            }
                        if (state.session != null)
                            ToolOutlinedButton(onClick = { model.attempt { model.service().pausePrompt() } }) {
                                Text(L("暂停显示与收音", "Pause Display & Audio"))
                            }
                    }
                    if (state.session?.mode == PageMode.PROMPT && state.session.phase == PagePhase.READY)
                        Note(L("清空屏幕会保留收音。", "Clearing the display keeps microphone capture active."))
                }
            }
        item { SectionLabel(L("眼镜音频", "Glasses Audio")) }
        item {
            ContentCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val receiving = state.audio.phase == AudioPhase.RECEIVING
                    Box(
                        Modifier.size(40.dp).background(
                            if (receiving) tokens.badgeBackground else tokens.cardIconBackground,
                            CircleShape,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Outlined.GraphicEq,
                            null,
                            Modifier.size(20.dp),
                            tint =
                                if (receiving) tokens.badgeForeground else tokens.iconForeground,
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(L("收音状态", "Capture Status"), style = MaterialTheme.typography.titleSmall)
                        Note(state.audio.detail)
                    }
                }
                if (state.audio.phase == AudioPhase.RECEIVING) {
                    val levels = model.state.audioLevels
                    val channels =
                        if (levels.channels == 1) listOf(L("单声道", "Mono") to levels.left)
                        else listOf(L("声道 1 · 本人", "Ch 1 · Wearer") to levels.left, L("声道 2 · 环境", "Ch 2 · Ambient") to levels.right)
                    channels.forEach { (label, rms) ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                label,
                                style = MaterialTheme.typography.labelMedium,
                                color = tokens.descriptionForeground,
                            )
                            LinearProgressIndicator(
                                progress = {
                                    ((20 * kotlin.math.log10(rms.coerceAtLeast(.00001)) + 60) / 60)
                                        .toFloat()
                                        .coerceIn(0f, 1f)
                                },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                                color = tokens.progressBarBackground,
                                trackColor = tokens.progressBarTrack,
                                strokeCap = StrokeCap.Round,
                                gapSize = 0.dp,
                                drawStopIndicator = {},
                            )
                        }
                    }
                }
                Note("仅在手机计算音量，不保存或上传音频。")
            }
        }
    }
}

@Composable
private fun FeatureTile(
    title: String,
    icon: ImageVector,
    modifier: Modifier,
    click: () -> Unit,
) {
    Surface(
        onClick = click,
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = tokens.cardBackground,
    ) {
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(36.dp).background(tokens.cardIconBackground, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(19.dp), tint = tokens.iconForeground)
            }
            Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 2)
        }
    }
}

@Composable
private fun DevicePicker(model: AppModel, actions: UiActions) {
    val s = model.state
    val ready = s.glasses.link.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY)
    val connecting =
        s.glasses.link.phase in setOf(LinkPhase.CONNECTING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(L("连接你的眼镜", "Connect Your Glasses"), style = MaterialTheme.typography.headlineSmall)
        Note(L("让眼镜保持唤醒，并先断开官方 App 或电脑与眼镜的连接。出现系统配对提示时，请在手机上确认。", "Keep your glasses awake and disconnect them from the official app or computer. Confirm the pairing prompt on your phone."))
        Text(s.glasses.link.detail, color = MaterialTheme.colorScheme.primary)
        if (!model.bluetoothAllowed) {
            ToolButton(onClick = actions.scan, modifier = Modifier.fillMaxWidth()) {
                Text(L("允许附近设备并扫描", "Allow Nearby Devices & Scan"))
            }
            TextButton(onClick = actions.appSettings) { Text(L("前往应用权限设置", "Open App Permissions")) }
        } else {
            ToolButton(
                onClick = actions.scan,
                enabled = !ready && !connecting && s.available,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Outlined.BluetoothSearching, null)
                Spacer(Modifier.width(8.dp))
                Text(L("扫描眼镜", "Scan for Glasses"))
            }
        }
        if (connecting || s.glasses.link.phase == LinkPhase.SCANNING)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(
            Modifier.heightIn(max = 300.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(s.devices, key = { it.bluetooth.address }) { device ->
                OutlinedCard(
                    onClick = { model.connect(device, false) },
                    enabled = !ready && !connecting,
                ) {
                    ListItem(
                        headlineContent = { Text(device.name) },
                        supportingContent = { Text(if (ready) L("连接已建立", "Connected") else L("点按连接", "Tap to connect")) },
                        leadingContent = { Icon(Icons.Outlined.Visibility, null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
            }
        }
        if (s.devices.isEmpty() && model.bluetoothAllowed && !connecting) Note(L("未发现眼镜时，可唤醒眼镜后重新扫描。", "No glasses found. Wake your glasses and scan again."))
        if (ready || connecting)
            ToolOutlinedButton(onClick = { model.attempt { model.service().disconnect() } }) {
                Text(if (ready) L("断开眼镜", "Disconnect Glasses") else L("取消连接", "Cancel"))
            }
    }
}

@Composable
private fun NavigationScreen(
    model: AppModel,
    actions: UiActions,
    sources: () -> Unit,
    connect: () -> Unit,
) {
    val s = model.state
    var lyricsOn by remember { mutableStateOf(s.mirrorLyrics) }
    var navOn by remember { mutableStateOf(s.mirrorNav) }
    LaunchedEffect(s.mirrorLyrics, s.mirrorNav) { lyricsOn = s.mirrorLyrics; navOn = s.mirrorNav }

    LazyColumn(
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item { SectionLabel(L("眼镜画面", "Glasses Display")) }
        item { GlassesOutputPreview(s.glasses) }
        item {
            ContentCard {
                Text(L("Glassly 常驻镜屏", "Glassly Persistent Page"), style = MaterialTheme.typography.titleMedium)
                Note(L("0xF0 像素页 540×220：导航箭头、距离、路名与歌词同屏；内容变化只重绘本页，不再整页退出重进。需要眼镜已刷入 CFW。", "0xF0 pixel page, 540×220: nav arrow, distance, road and lyrics on one page — updates repaint in place instead of reopening. Requires a CFW build on the glasses."))
                Text(s.glasslyStatus, style = MaterialTheme.typography.bodyLarge)
                val preview = s.glasslyPreview
                preview?.let { bitmap ->
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = L("镜屏预览", "Page preview"),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.FillWidth,
                    )
                }
                if (s.glasses.link.phase != LinkPhase.FULL)
                    ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                        Text(L("连接眼镜", "Connect Glasses"))
                    }
                else if (!s.glasslyActive)
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ToolButton(onClick = { model.attempt { model.service().startGlassly(lyricsOn, navOn) } }, modifier = Modifier.fillMaxWidth()) {
                            Text(L("开启 Glassly 镜屏", "Start Glassly Page"))
                        }
                        ToolOutlinedButton(onClick = { model.attempt { model.service().previewGlassly() } }, modifier = Modifier.fillMaxWidth()) {
                            Text(L("本地预览（不上镜）", "Local Preview (no lens)"))
                        }
                    }
                else {
                    var line by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = line, onValueChange = { line = it },
                        label = { Text(L("推送一行文字到镜片", "Push a line to the lens")) },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ToolButton(onClick = { model.attempt { model.service().pushGlasslyLine(line) } }) {
                            Text(L("推送", "Push"))
                        }
                        ToolOutlinedButton(onClick = { model.attempt { model.service().pushGlasslyLine("") } }) {
                            Text(L("清除", "Clear"))
                        }
                    }
                    ToolOutlinedButton(onClick = { model.attempt { model.service().stopGlassly() } }, modifier = Modifier.fillMaxWidth()) {
                        Text(L("关闭 Glassly 镜屏", "Stop Glassly Page"))
                    }
                }
            }
        }
        item {
            ContentCard {
                Text(L("本地镜屏", "Local Mirror"), style = MaterialTheme.typography.titleMedium)
                Note(L("从本机 3081 插件读取歌词与导航，直接画到眼镜，不经过 DSH 网关。", "Reads lyrics and navigation from the local 3081 plugin straight to the glasses — no DSH gateway."))
                Text(s.mirrorStatus, style = MaterialTheme.typography.bodyLarge)
                if (s.glasses.link.phase != LinkPhase.FULL)
                    ToolButton(onClick = connect, modifier = Modifier.fillMaxWidth()) {
                        Text(L("连接眼镜", "Connect Glasses"))
                    }
                else if (!s.mirrorActive)
                    ToolButton(onClick = { model.attempt { model.service().startMirror(lyricsOn, navOn) } }, modifier = Modifier.fillMaxWidth()) {
                        Text(L("开启镜屏", "Start Mirror"))
                    }
                else {
                    Note(L("麦克风会话期间镜屏自动让位，结束后恢复。", "Mirror yields during mic sessions and resumes afterwards."))
                }
            }
        }
        item {
            ContentCard {
                Text(L("显示内容", "What to Show"), style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(lyricsOn, onCheckedChange = {
                        lyricsOn = it
                        if (s.mirrorActive) model.attempt { model.service().setMirrorFeatures(lyricsOn, navOn) }
                    })
                    Column {
                        Text(L("歌词常驻", "Persistent Lyrics"))
                        Note(L("镜片上方 2 行：当前歌词 + 翻译 / 下一句。", "Top 2 rows: current lyric + translation / next line."))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(navOn, onCheckedChange = {
                        navOn = it
                        if (s.mirrorActive) model.attempt { model.service().setMirrorFeatures(lyricsOn, navOn) }
                    })
                    Column {
                        Text(L("导航显示", "Navigation"))
                        Note(L("镜片下方 3 行：转向箭头 + 距离 + 路名（来自高德）。", "Bottom 3 rows: turn arrow + distance + road (from Amap)."))
                    }
                }
                if (s.mirrorActive)
                    ToolOutlinedButton(onClick = { model.attempt { model.service().stopMirror() } }, modifier = Modifier.fillMaxWidth()) {
                        Text(L("关闭镜屏", "Stop Mirror"))
                    }
            }
        }
        item {
            ContentCard {
                Text(L("数据源", "Data Source"), style = MaterialTheme.typography.titleMedium)
                Note(L("歌词来自网易云 LRC，导航来自高德通知，均由 3081 插件在本地聚合。", "Lyrics from NetEase LRC, navigation from Amap notifications — aggregated locally by the 3081 plugin."))
                Note(L("需保持 dsh-go-watch 插件运行。下列按钮可打开高德开始导航。", "Keep the dsh-go-watch plugin running. Open Amap below to start navigation."))
                TextButton(onClick = actions.openGaode) { Text(L("在高德中查看路线", "View Route in Amap")) }
            }
        }
    }
}
