// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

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
        com.openrayneo.android.local.toolbox.ToolDeepLink.parse(raw)?.let { deepLinkTool.value = it }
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
            com.openrayneo.android.newui.theme.MonetTheme(appearance = model.appearance) {
                // Hold the launch screen just long enough to be read, then fade to the real UI.
                var showLaunch by remember { mutableStateOf(true) }
                var showModules by remember { mutableStateOf(false) }
                var showDeviceSettings by remember { mutableStateOf(false) }
                var openToolId by deepLinkTool
                // 壳层 Tab 由这里托管：整屏浮层返回后仍停在原来的页面。
                val shellTab = remember { mutableStateOf(if (deepLinkTool.value != null) com.openrayneo.android.newui.shell.MonetTab.ASSISTANT else com.openrayneo.android.newui.shell.MonetTab.GLASSES) }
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
                // 只有已经在眼镜页（且没有浮层）时才允许真的退出。
                BackHandler(
                    enabled = openToolId == null && !showDeviceSettings && !showModules &&
                        shellTab.value != com.openrayneo.android.newui.shell.MonetTab.GLASSES,
                ) { shellTab.value = com.openrayneo.android.newui.shell.MonetTab.GLASSES }
                Box(Modifier.fillMaxSize()) {
                if (showModules) {
                    // 模块页仍是一屏完整列表：宫格只放高频的四格，长尾全在这里。
                    com.openrayneo.android.newui.ModulesScreen(
                        model,
                        onOpenMemory = {
                            showModules = false
                            shellTab.value = com.openrayneo.android.newui.shell.MonetTab.MEMORY
                        },
                        onBack = { showModules = false },
                    )
                } else if (showDeviceSettings) {
                    com.openrayneo.android.newui.DeviceSettingsScreen(model) { showDeviceSettings = false }
                } else if (openToolId != null) {
                    // 自制工具首屏：整屏接管，返回即回助手页（对话上下文不丢）。
                    com.openrayneo.android.newui.pages.ToolScreen(
                        toolId = openToolId!!,
                        onBack = { openToolId = null },
                    )
                } else {
                com.openrayneo.android.newui.shell.MonetApp(
                    assistant = { openMemory -> com.openrayneo.android.newui.pages.MonetAssistantPage(model, onOpenMemory = openMemory, onOpenModules = { showModules = true }, onOpenTool = { openToolId = it }) },
                    glasses = {
                        com.openrayneo.android.newui.pages.MonetGlassesPage(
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
                                    if (model.service().mirrorActive) model.service().stopMirror()
                                    else model.service().startMirror()
                                }
                            },
                            onOpenDeviceSettings = { showDeviceSettings = true },
                            onOpenModules = { showModules = true },
                            devices = model.state.devices,
                            onPickDevice = { device, bleOnly -> model.attempt { model.service().connect(device, bleOnly) } },
                        )
                    },
                    memory = { com.openrayneo.android.newui.pages.MonetMemoryPage(model) },
                    settings = { com.openrayneo.android.newui.pages.MonetSettingsPage(model) },
                    talkOverlay = { onClose ->
                        com.openrayneo.android.newui.TalkSheet(model, onClose)
                    },
                    tabControl = shellTab,
                )
                }
                AnimatedVisibility(
                    visible = showLaunch,
                    enter = EnterTransition.None,
                    exit = fadeOut(tween(320)),
                ) { com.openrayneo.android.newui.LaunchScreen() }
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
                        model.notice = L("OpenRayneo 已连接眼镜。", "OpenRayneo is already connected to your glasses.")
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
        // M2：回前台恢复平台计时（切后台 pauseAll 保留状态，见 v1.2 §7.3）。
        com.openrayneo.android.local.TimerService.resumeAll()
    }

    override fun onPause() {
        // 后台常驻开着时计时继续跑（前台服务在盯着），只有关掉常驻才按老逻辑暂停。
        if (!model.alwaysOn) com.openrayneo.android.local.TimerService.pauseAll()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("voiceSource", voiceSource.name)
        super.onSaveInstanceState(outState)
    }
}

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
