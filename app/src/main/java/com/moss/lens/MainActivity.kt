// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.provider.ContactsContract
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

internal class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()

    /** 深链要打开的工具 id：提到 Activity 层，冷启动与 onNewIntent 都能落到同一处。 */
    private val deepLinkTool = androidx.compose.runtime.mutableStateOf<String?>(null)
    private var exportRecord: String? = null
    private val exportAudio = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
        val id = exportRecord; exportRecord = null
        if (uri != null && id != null) model.exportRecording(id, uri)
    }
    private var voiceSource = AnswerSource.MOBILE_AGENT
    private val contact = registerForActivityResult(ActivityResultContracts.PickContact()) { uri ->
        if (uri != null) model.attempt {
            contentResolver.query(uri, arrayOf(ContactsContract.Contacts.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) model.selectedContact = SelectedContact(cursor.getString(0), uri.toString())
            }
        }
    }
    private val permissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            model.refreshPermissions()
            if (model.wantsScan) {
                model.wantsScan = false
                if (model.bluetoothAllowed) model.scan()
                else model.error = L(
                    "连接眼镜需要附近设备权限。可以稍后在设置中授权，其他配置仍可使用。",
                    "Nearby Devices permission is required to connect glasses. You can grant it later in Settings.",
                )
            }
        }
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (PhoneLocation.allowed(this)) model.attempt { model.service().enableLocationWhileVisible() }
    }
    private val importFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                model.attempt {
                    val bytes = contentResolver.openInputStream(uri)!!.use { it.readNBytes(16385) }
                    require(bytes.size <= 16384) { "配置文件过大" }
                    model.importConfig(JSONObject(String(bytes, Charsets.UTF_8)))
                }
        }
    private val speech =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val text =
                    result.data
                        ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                        ?.firstOrNull()
                        .orEmpty()
                if (voiceSource == AnswerSource.MOBILE_AGENT) model.phoneDraft = text
                else model.computerDraft = text
            }
        }

    /** moss://tool/<id> → 直接开工具页；解析不出来就当普通启动，不打扰。 */
    private fun handleDeepLink(intent: Intent?) {
        val raw = intent?.dataString ?: return
        com.moss.lens.local.toolbox.ToolDeepLink.parse(raw)?.let { deepLinkTool.value = it }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleDeepLink(intent)
        voiceSource =
            savedInstanceState?.getString("voiceSource")?.let(AnswerSource::valueOf)
                ?: AnswerSource.MOBILE_AGENT
        enableEdgeToEdge()
        setContent {
            com.moss.lens.newui.theme.MonetTheme(appearance = model.appearance) {
                // Hold the launch screen just long enough to be read, then fade to the real UI.
                var showLaunch by remember { mutableStateOf(true) }
                var showModules by remember { mutableStateOf(false) }
                var showDeviceSettings by remember { mutableStateOf(false) }
                var openToolId by deepLinkTool
                // 壳层 Tab 由这里托管：整屏浮层返回后仍停在原来的页面。
                val shellTab = remember { mutableStateOf(if (deepLinkTool.value != null) com.moss.lens.newui.shell.MonetTab.ASSISTANT else com.moss.lens.newui.shell.MonetTab.GLASSES) }
                LaunchedEffect(Unit) {
                    delay(820)
                    showLaunch = false
                }
                // 整屏浮层的统一返回兜底：只要有浮层开着，滑屏返回 / 返回键只关浮层，
                // 不能把 Activity 结束掉退回桌面。内层页面自己的 BackHandler 会先接管。
                BackHandler(enabled = openToolId != null || showDeviceSettings || showModules) {
                    when {
                        openToolId != null -> openToolId = null
                        showDeviceSettings -> showDeviceSettings = false
                        showModules -> showModules = false
                    }
                }
                // 再兜一层：停在助手 / 记忆 / 设置页时，返回先回默认的「眼镜」页，而不是直接退出 App。
                BackHandler(
                    enabled = openToolId == null && !showDeviceSettings && !showModules &&
                        shellTab.value != com.moss.lens.newui.shell.MonetTab.GLASSES,
                ) { shellTab.value = com.moss.lens.newui.shell.MonetTab.GLASSES }
                // 最后兜底：已经在眼镜页且没有浮层（含启动屏还在的那 0.8 秒）时，返回不再直接退桌面。
                // 2 秒内再按一次才真的退出——后台常驻开着时，一次滑屏就把 Agent / MCP / 眼镜连接一起带走。
                val lastBackAt = remember { androidx.compose.runtime.mutableLongStateOf(0L) }
                BackHandler(
                    enabled = openToolId == null && !showDeviceSettings && !showModules &&
                        (showLaunch || shellTab.value == com.moss.lens.newui.shell.MonetTab.GLASSES),
                ) {
                    val now = System.currentTimeMillis()
                    if (now - lastBackAt.longValue < EXIT_CONFIRM_MS) {
                        finish()
                    } else {
                        lastBackAt.longValue = now
                        android.widget.Toast.makeText(
                            this@MainActivity,
                            L("再按一次退出 Moss", "Press back again to exit Moss"),
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                Box(Modifier.fillMaxSize()) {
                if (showModules) {
                    // 模块页仍是一屏完整列表：宫格只放高频的四格，长尾全在这里。
                    com.moss.lens.newui.ModulesScreen(
                        model,
                        onOpenMemory = {
                            showModules = false
                            shellTab.value = com.moss.lens.newui.shell.MonetTab.MEMORY
                        },
                        onBack = { showModules = false },
                    )
                } else if (showDeviceSettings) {
                    com.moss.lens.newui.DeviceSettingsScreen(model) { showDeviceSettings = false }
                } else if (openToolId != null) {
                    // 自制工具首屏：整屏接管，返回即回助手页（对话上下文不丢）。
                    com.moss.lens.newui.pages.ToolScreen(
                        toolId = openToolId!!,
                        onBack = { openToolId = null },
                    )
                } else {
                com.moss.lens.newui.shell.MonetApp(
                    assistant = { openMemory -> com.moss.lens.newui.pages.MonetAssistantPage(model, onOpenMemory = openMemory, onOpenModules = { showModules = true }, onOpenTool = { openToolId = it }) },
                    glasses = {
                        com.moss.lens.newui.pages.MonetGlassesPage(
                            model,
                            onConnect = {
                                if (model.bluetoothAllowed) model.scan()
                                else {
                                    model.wantsScan = true
                                    permissions.launch(
                                        arrayOf(
                                            android.Manifest.permission.BLUETOOTH_SCAN,
                                            android.Manifest.permission.BLUETOOTH_CONNECT,
                                        )
                                    )
                                }
                            },
                            onToggleMirror = {
                                model.attempt {
                                    val svc = model.service()
                                    if (svc.glasslyActive) {
                                        svc.stopGlassly()
                                    } else {
                                        // 0xF0 像素页是自建固件真正拥有的一条通道；0x13 网格是原厂
                                        // 字幕页，自建固件上页面会话常常起不来。界面按钮先走 0xF0。
                                        if (svc.mirrorActive) svc.stopMirror()
                                        svc.startGlassly()
                                    }
                                }
                            },
                            onToggleAppsAnswer = {
                                model.attempt {
                                    val svc = model.service()
                                    svc.setAppsAnswering(!svc.glassesApps.answering)
                                }
                            },
                            onOpenDeviceSettings = { showDeviceSettings = true },                            onOpenModules = { showModules = true },
                            devices = model.state.devices,
                            onPickDevice = { device, bleOnly -> model.attempt { model.service().connect(device, bleOnly) } },
                        )
                    },
                    memory = { com.moss.lens.newui.pages.MonetMemoryPage(model) },
                    settings = { com.moss.lens.newui.pages.MonetSettingsPage(model) },
                    talkOverlay = { onClose ->
                        com.moss.lens.newui.TalkSheet(model, onClose)
                    },
                    tabControl = shellTab,
                )
                }
                AnimatedVisibility(
                    visible = showLaunch,
                    enter = EnterTransition.None,
                    exit = fadeOut(tween(320)),
                ) { com.moss.lens.newui.LaunchScreen() }
                }
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun switchGlassesApp(official: Boolean) {
        if (model.switchingApps) return
        if (!official && !model.bluetoothAllowed) {
            model.error = L("连接眼镜需要附近设备权限，请先在设置中授权。", "Grant Nearby Devices permission in Settings before connecting glasses.")
            return
        }
        val launch = if (official) AppSwitcher.findOfficialLaunchIntent(packageManager) else null
        if (official && launch == null) {
            model.error = L(
                "未检测到已安装的雷鸟官方 App（com.rayneo.venus / com.rayneo.venus.pub）。",
                "Official RayNeo app is not installed (com.rayneo.venus / com.rayneo.venus.pub).",
            )
            return
        }
        model.switchingApps = true
        lifecycleScope.launch {
            try {
                if (official) {
                    runCatching { model.service().disconnect() }
                    runCatching {
                        withTimeout(8000) {
                            while (model.state.glasses.link.phase != LinkPhase.DISCONNECTED || model.state.glasses.disconnecting) {
                                delay(100)
                            }
                        }
                    }
                    val helperResult = AppSwitcher.notifyPcHelperIfConfigured(model.config, official = true)
                    if (helperResult is AppSwitcher.HelperOutcome.Failed) {
                        model.error = L(
                            "本机切换助手调用失败（${helperResult.message}），请检查助手服务。",
                            "Local switch helper failed (${helperResult.message}). Check helper service.",
                        )
                        return@launch
                    }
                    startActivity(launch!!)
                    model.notice = L(
                        "已释放眼镜连接并切换到官方 App，无需解绑。",
                        "Released glasses connection and switched to the official RayNeo app without unlinking.",
                    )
                } else {
                    val helperResult = AppSwitcher.notifyPcHelperIfConfigured(model.config, official = false)
                    if (helperResult is AppSwitcher.HelperOutcome.Failed) {
                        model.error = L(
                            "本机切换助手调用失败（${helperResult.message}），请先在官方 App 中断开眼镜后重试。",
                            "Local switch helper failed (${helperResult.message}). Disconnect the official app first and retry.",
                        )
                        return@launch
                    }
                    delay(600)
                    if (model.state.glasses.link.phase != LinkPhase.FULL) {
                        runCatching { model.service().connection.showBonded() }
                        val choices = model.state.devices
                        val savedAddress = model.lastGlassesAddress
                        val selected = if (savedAddress.isNotBlank()) {
                            choices.firstOrNull { it.bluetooth.address == savedAddress }
                        } else {
                            choices.singleOrNull()
                        }
                        if (selected != null) model.connect(selected, false)
                        else model.notice = L(
                            "未找到上次连接的眼镜；请确认官方 App 已释放连接，再点“连接眼镜”手动选择。",
                            "Saved glasses not found. Ensure the official app released the link, then tap Connect to choose.",
                        )
                    } else {
                        model.notice = L("Moss 已连接眼镜。", "Moss is already connected to your glasses.")
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                model.error = error.message ?: L("切换 App 失败", "Failed to switch apps")
            } finally {
                model.switchingApps = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        model.refreshPermissions()
        model.refreshBatteryState()
        // 镜屏是单图层：前台才归 App，后台让回原厂桌面，否则两边同时重绘会闪。
        runCatching { model.service().setLensForeground(true) }
        // M2：回前台恢复平台计时（切后台 pauseAll 保留状态，见 v1.2 §7.3）。
        com.moss.lens.local.TimerService.resumeAll()
    }

    override fun onPause() {
        runCatching { model.service().setLensForeground(false) }
        // 后台常驻开着时计时继续跑（前台服务在盯着），只有关掉常驻才按老逻辑暂停。
        if (!model.alwaysOn) com.moss.lens.local.TimerService.pauseAll()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("voiceSource", voiceSource.name)
        super.onSaveInstanceState(outState)
    }
}

/** 首页（眼镜页）连续两次返回才退出的时间窗：太短误触退桌面，太长等于没拦。 */
private const val EXIT_CONFIRM_MS = 2_000L

internal data class UiActions(
    val bluetoothPermission: () -> Unit,
    val exportRecording: (String) -> Unit,
    val contact: () -> Unit,
    val locationPermission: () -> Unit,
    val scan: () -> Unit,
    val notificationAccess: () -> Unit,
    val notificationPermission: () -> Unit,
    val appSettings: () -> Unit,
    val openGaode: () -> Unit,
    val importConfig: () -> Unit,
    val voice: (AnswerSource) -> Unit,
    val switchOfficialApp: (Boolean) -> Unit,
)
