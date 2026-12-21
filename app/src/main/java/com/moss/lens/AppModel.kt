// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.app.NotificationManager
import android.content.*
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import org.json.JSONObject

internal data class ChatRecord(val question: String, val answer: String, val at: Long = 0L, val source: String = "assistant")
internal data class SelectedContact(val name: String, val uri: String)

internal data class CompanionState(
    val available: Boolean = false,
    val glasses: GlassesState = GlassesState(),
    val conversation: ConversationState = ConversationState(),
    val deviceSettings: DeviceSettingsState = DeviceSettingsState(),
    val content: CompanionContentState = CompanionContentState(),
    val teleprompter: TeleprompterState = TeleprompterState(),
    val agentServer: AgentServerState = AgentServerState(),
    val recordSync: AgentServerState = AgentServerState(notice = "相遇同步已关闭"),
    val phoneEphemeral: Boolean = false,
    val nativeWakeAvailable: Boolean = false,
    val devices: List<RayneoConnection.Device> = emptyList(),
    val navigationEntries: List<NavigationFeed.Entry> = emptyList(),
    val navigationStatus: String = "在高德开始导航后，回到这里跟随通知",
    // Local mirror screen (3081): independent lyrics/navigation feature switches.
    val mirrorActive: Boolean = false,
    val mirrorLyrics: Boolean = true,
    val mirrorNav: Boolean = true,
    val mirrorStatus: String = "镜屏未开启",
    // Glassly (0xF0) persistent page: navigation + lyrics on one 540x220 page, repaint in place.
    val glasslyActive: Boolean = false,
    val glasslyStatus: String = "镜屏未开启",
    val glasslyPreview: android.graphics.Bitmap? = null,
    /** Moss custom-firmware extension handshake (0xF0 0x7E): edition, version, capability bits. */
    val mossFirmware: MossFirmwareState = MossFirmwareState(),
    /** 0x06: the on-board mini-programs the glasses announced, and whether we answered them. */
    val glassesApps: String = "尚未上报",
    val glassesAppsAnswering: Boolean = false,
    /** The exact 540x220 frame the lens is showing right now (HUD mode). */
    val hudPreview: android.graphics.Bitmap? = null,
    val notificationConnected: Boolean = false,
    val phoneQuestion: String = "",
    val phoneAnswer: String = "",
    val phoneRunning: Boolean = false,
    val phoneStatus: String = "配置模型后即可开始对话",
    // A mutating tool call waiting for the user's allow/deny (shown as a card in the Assistant tab).
    val pendingTool: ToolConfirm? = null,
    // Model actually serving the last turn (may be a fallback after a model was parked).
    val brainModel: String = "",
    val mcpUrl: String = "",
    val mcpToken: String = "",
    /** MCP 起不来时的原因（多半是端口被 1.x 老包占着）；空串表示正常。 */
    val mcpError: String = "",
    val computerQuestion: String = "",
    val computerAnswer: String = "",
    val computerRunning: Boolean = false,
    val computerStatus: String = "电脑尚未连接",
    val computerConnected: Boolean = false,
    val approvals: List<CodexClient.Request> = emptyList(),
    val logs: List<String> = emptyList(),
    val audioLevels: PromptAudio.State = PromptAudio.State(),
    val notificationReadStatus: String = "等待通知监听服务",
    val notificationSnapshotAt: Long = 0,
    val notificationReadPhase: NotificationReadPhase = NotificationReadPhase.DISCONNECTED,
    /** 前台常驻服务是否在跑：关掉后 Agent / MCP 只在界面活着时有效。 */
    val serviceForeground: Boolean = false,
)

internal class AppModel(application: Application) : AndroidViewModel(application) {
    private val context = application
    private val preferences = context.getSharedPreferences("companion_ui", Context.MODE_PRIVATE)
    private val settings = AppSettings(context)
    @SuppressLint(
        "StaticFieldLeak"
    ) // Application-bound service; the binding and observer are released in onCleared.
    private var bridge: BridgeService? = null
    private var bound = false
    var state by mutableStateOf(CompanionState())
        private set

    var config by mutableStateOf(JSONObject())
        private set

    val mobileModelConfigured: Boolean get() = MobileModelEndpoint.isConfigured(
        config.optString("modelUrl"), config.optString("modelName"), config.optString("modelKey"))

    var error by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var bluetoothAllowed by mutableStateOf(false)
        private set

    var notificationAllowed by mutableStateOf(false)
        private set

    var backgroundNotifications by mutableStateOf(false)
        private set

    var onboarding by mutableStateOf(!preferences.getBoolean("onboardingComplete", false))
        private set

    var onboardingStep by mutableIntStateOf(preferences.getInt("onboardingStep", 0))
        private set

    var appearance by mutableStateOf(preferences.getString("appearance", "system") ?: "system")
        private set

    val language: String
        get() = AppLanguage.mode.key

    val syncGlassesLanguage: Boolean
        get() = AppLanguage.syncGlassesLanguage

    var deviceName by
        mutableStateOf(preferences.getString("deviceName", "RayNeo iO") ?: "RayNeo iO")
        private set

    var lastGlassesAddress by
        mutableStateOf(preferences.getString("lastGlassesAddress", "") ?: "")
        private set

    var switchingApps by mutableStateOf(false)

    /** 后台常驻开关：默认开。开着时一进 App 就把服务立成前台服务，划掉任务卡也不会把 Agent 带走。 */
    var alwaysOn by mutableStateOf(settings.read().optBoolean("alwaysOn", true))
        private set

    /** 系统是否已把本 App 排除在电池优化之外（Doze 白名单）。 */
    var batteryExempt by mutableStateOf(false)
        private set

    fun setAlwaysOnMode(enabled: Boolean) {        alwaysOn = enabled
        settings.save(settings.read().put("alwaysOn", enabled))
        if (enabled) BridgeService.ensureRunning(context) else { BridgeService.stopRunning(context); bridge?.standDown() }
        main.postDelayed({ refresh() }, 300)
    }

    fun setAutoSummary(enabled: Boolean) {
        settings.save(settings.read().put("autoSummary", enabled))
        main.postDelayed({ refresh() }, 300)
    }

    fun refreshBatteryState() {
        batteryExempt = context.getSystemService(android.os.PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }

    /** 申请电池优化白名单；没有直弹窗的机型退回「电池优化」列表页。 */
    fun requestIgnoreBatteryOptimizations() {
        val direct = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(android.net.Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val list = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(direct) }
            .onFailure { runCatching { context.startActivity(list) } }
        main.postDelayed({ refreshBatteryState() }, 1_500)
    }

    var phoneDraft by mutableStateOf("")
    var selectedContact by mutableStateOf<SelectedContact?>(null)
    var computerDraft by mutableStateOf("")
    var phoneHistory by mutableStateOf<List<ChatRecord>>(emptyList())
    /** Long-term notes written by the assistant (\u8bb0\u4f4f X) — shown on the Memory tab. */
    var brainNotes by mutableStateOf<List<String>>(emptyList())
    /** "新对话" hides everything older than this instant without deleting the underlying records. */
    var historyEpoch by mutableStateOf(0L)
    /** Voice turns from ConversationRepository, merged into the Assistant screen timeline. */
    var voiceHistory by mutableStateOf<List<ChatRecord>>(emptyList())
        private set

    var computerHistory by mutableStateOf<List<ChatRecord>>(emptyList())
        private set

    // Form drafts survive activity recreation without writing secrets into saved instance state.
    val formDrafts = mutableStateMapOf<String, String>()
    var wantsScan = false
    private val files = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    fun exportRecording(id: String, uri: android.net.Uri) {
        val s = service(); val record = s.conversations.repository.records.first { it.id == id }
        files.execute {
            val result = runCatching { context.contentResolver.openOutputStream(uri)!!.use { s.conversations.recordings.exportWav(record.audioId ?: id, record.audioSamples, it) } }
            main.post { result.fold({ notice = "会议音频已导出到所选位置" }, { error = it.message ?: "导出失败" }) }
        }
    }
    private val observer: () -> Unit = { refresh() }
    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                bridge = (binder as BridgeService.LocalBinder).service
                bridge!!.observers.add(observer)
                refresh()
                if (bluetoothAllowed) runCatching { bridge!!.connection.showBonded() }
                if (wantsScan && bluetoothAllowed) {
                    wantsScan = false
                    scan()
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                bridge = null
                state = CompanionState()
            }
        }

    init {
        AppLanguage.init(context)
        attempt {
            config = settings.read()
            resetFormDrafts()
        }
        refreshPermissions()
        bound =
            context.bindService(
                Intent(context, BridgeService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        if (!bound) error = "暂时无法启动连接服务，请重新打开应用"
        refreshBatteryState()
        // 常驻：一进 App 就把服务启动成前台服务，之后界面被回收 / 任务被划掉都不影响 Agent。
        if (alwaysOn) BridgeService.ensureRunning(context)
    }

    fun attempt(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            error = failure.message ?: "操作未完成，请重试"
        }
    }

    fun service(): BridgeService = checkNotNull(bridge) { "连接服务正在准备，请稍后重试" }

    /** Force a state refresh (e.g. when entering the Assistant tab) so merged voice history is current. */
    fun refreshNow() { refresh() }

    /** Live transcript of the DSH session that glasses voice is joined to (polled while the Assistant page is open). */
    var dshLines by mutableStateOf<List<DshGateway.DshLine>>(emptyList())
        private set
    var dshSyncedAt by mutableStateOf(0L)
        private set
    var dshSyncError by mutableStateOf("")
        private set
    /** Result line of the “测试连接” button: gateway address, health, key length, session count. */
    var dshDiag by mutableStateOf("")
        private set
    private var dshBusy = false
    @Volatile private var dshDiagBusy = false

    fun testDsh() {
        if (dshDiagBusy) return
        dshDiagBusy = true
        dshDiag = "检测中…"
        files.execute {
            val text = runCatching { service().dshDiagnose() }.getOrElse { "检测失败：${it.message}" }
            main.post { dshDiag = text; dshDiagBusy = false }
        }
    }

    fun refreshDsh() {
        if (dshBusy) return
        val config = runCatching { settings.read() }.getOrNull() ?: return
        var session = config.optString("dshSessionId").trim()
        dshBusy = true
        files.execute {
            val result = runCatching {
                if (session.isBlank()) session = DshGateway.latestSession(config)
                if (session.isBlank()) emptyList() else DshGateway.transcript(config, session)
            }
            main.post {
                dshBusy = false
                result.onSuccess {
                    dshLines = it
                    dshSyncedAt = System.currentTimeMillis()
                    dshSyncError = ""
                }.onFailure {
                    dshSyncError = it.message ?: "DSH 读取失败"
                }
            }
        }
    }

    private fun refresh() {
        val s = bridge ?: return
        voiceHistory = s.voiceHistory()
        brainNotes = s.brainNotes()
        state =
            CompanionState(
                available = true,
                glasses = s.state,
                conversation = s.conversations.state,
                deviceSettings = s.deviceSettings.state,
                content = s.content.state,
                teleprompter = s.teleprompter.state,
                agentServer = s.agentServer.state,
                recordSync = s.recordSync.state,
                phoneEphemeral = s.agent.ephemeral,
                nativeWakeAvailable = s.voiceTransport.nativeActive,
                devices = s.devices.values.toList(),
                navigationEntries = s.navigation.entries.values.toList(),
                navigationStatus = s.navigation.status,
                mirrorActive = s.mirrorActive,
                mirrorLyrics = s.mirrorLyricsEnabled,
                mirrorNav = s.mirrorNavEnabled,
                mirrorStatus = s.mirrorStatus,
                glasslyActive = s.glasslyActive,
                glasslyStatus = s.glasslyStatus,
                glasslyPreview = s.glasslyPreview,
                mossFirmware = s.mossFirmware.state,
                glassesApps = runCatching { s.glassesApps.summary() }.getOrDefault("尚未上报"),
                glassesAppsAnswering = runCatching { s.glassesApps.answering }.getOrDefault(false),
                hudPreview = s.hudPreview,
                notificationConnected = s.navigation.connected,
                phoneQuestion = s.agent.question,
                phoneAnswer = s.agent.answer,
                phoneRunning = s.agent.running,
                phoneStatus = s.agent.status,
                pendingTool = ToolConfirmGate.pending,
                brainModel = runCatching { s.brainModel() }.getOrDefault(""),
                mcpUrl = runCatching { s.mcpInfo().optString("url") }.getOrDefault(""),
                mcpToken = runCatching { s.mcpInfo().optString("token") }.getOrDefault(""),
                mcpError = runCatching { s.mcpInfo().optString("error") }.getOrDefault(""),
                computerQuestion = s.codex.question,
                computerAnswer = s.codex.answer,
                computerRunning = s.codex.running,
                computerStatus = s.codex.status,
                computerConnected = s.codex.connected,
                approvals = s.codex.requests.toList(),
                logs = s.logs.toList(),
                audioLevels = s.audioLevels,
                notificationReadStatus = s.navigation.listenerState.detail,
                notificationSnapshotAt = s.navigation.lastSnapshotAt,
                notificationReadPhase = s.navigation.listenerState.phase,
                serviceForeground = s.isForegroundRunning,
            )
    }

    fun refreshPermissions() {
        bluetoothAllowed =
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
                context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
        notificationAllowed =
            context
                .getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(
                    ComponentName(context, NavigationNotifications::class.java)
                )
        backgroundNotifications =
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        NavigationNotifications.refresh(context, foreground = true)
    }

    fun scan() = attempt {
        if (bridge == null) {
            wantsScan = true
            return@attempt
        }
        service().scan()
        service().connection.showBonded()
    }

    fun connect(device: RayneoConnection.Device, diagnostic: Boolean) = attempt {
        service().connect(device, diagnostic)
        deviceName = device.name
        lastGlassesAddress = device.bluetooth.address
        preferences.edit()
            .putString("deviceName", deviceName)
            .putString("lastGlassesAddress", lastGlassesAddress)
            .apply()
    }

    fun saveConfig(values: Map<String, String>) = attempt {
        val old = settings.read()
        val updated = JSONObject(old.toString())
        values.forEach { (key, value) -> updated.put(key, value.trim()) }
        val mobileChanged =
            listOf("modelUrl", "modelName", "modelKey", "mobileAgentBackend").any {
                old.optString(it) != updated.optString(it)
            }
        val computerChanged =
            listOf("codexUrl", "codexToken", "codexCwd").any {
                old.optString(it) != updated.optString(it)
            }
        if (computerChanged) updated.remove("codexThread")
        updated.remove("amapKey")
        updated.remove("amapConsent")
        settings.save(updated)
        if (mobileChanged) {
            bridge?.clearAgent()
            phoneHistory = emptyList()
        }
        if (computerChanged) {
            bridge?.closeCodex()
            computerHistory = emptyList()
        }
        config = updated
        bridge?.conversations?.configurationChanged()
        resetFormDrafts()
        notice = "配置已加密保存"
    }

    private fun resetFormDrafts() {
        configurationKeys.forEach {
            formDrafts[it] = config.optString(it)
        }
    }

    fun importConfig(data: JSONObject) {
        val keys = configurationKeys
        saveConfig(keys.filter { data.has(it) }.associateWith { data.getString(it) })
    }
    companion object {
        val configurationKeys = listOf("modelUrl", "modelName", "modelKey", "mobileAgentBackend", "localAgentPort", "codexUrl", "codexCwd", "codexToken",
            "asrKey", "asrUrl", "asrModel", "decisionKey", "decisionUrl", "decisionModel", "nativeAutoAnswer", "audioChannel",
            "speakerThreshold", "selfVoiceAutoLearn", "voiceRoutingPrompt", "memoryPrompt", "memoryAutoSummary", "answerClearSeconds", "saveMeetingAudio")
    }

    /** Allow/deny a pending mutating tool call (the brain thread is blocked waiting for this). */
    fun resolveTool(id: String, allow: Boolean) {
        ToolConfirmGate.resolve(id, allow)
        refresh()
    }

    fun send(source: AnswerSource) = attempt {
        val mobile = source == AnswerSource.MOBILE_AGENT
        val text = (if (mobile) phoneDraft else computerDraft).trim()
        require(text.isNotBlank()) { "先写下你的问题" }
        val old =
            if (mobile) ChatRecord(state.phoneQuestion, state.phoneAnswer, at = System.currentTimeMillis())
            else ChatRecord(state.computerQuestion, state.computerAnswer, at = System.currentTimeMillis())
        val oldWasEphemeral = state.phoneEphemeral
        service().submitAnswer(source, text)
        if (mobile) {
            if (old.question.isNotBlank() && !oldWasEphemeral) phoneHistory = (phoneHistory + old).takeLast(30)
            phoneDraft = ""
        } else {
            if (old.question.isNotBlank()) computerHistory = (computerHistory + old).takeLast(30)
            computerDraft = ""
        }
    }

    fun clearBrainNotes() = attempt {
        service().clearBrainNotes()
        brainNotes = emptyList()
    }

    /** Fire-and-forget gateway warm-up so the first question of a session pays 0.4s, not 0.8s. */
    fun warmBrain() { runCatching { service().warmBrain() } }

    fun newConversation(source: AnswerSource) = attempt {
        if (source == AnswerSource.MOBILE_AGENT) {
            // Clear the visible list first: if the service-side reset throws (e.g. DSH Go not
            // running), the button must still visibly start a new conversation.
            phoneHistory = emptyList()
            historyEpoch = System.currentTimeMillis()
            service().newMobileConversation()
        } else {
            computerHistory = emptyList()
            service().newCodexConversation()
        }
    }

    fun step(value: Int) {
        onboardingStep = value.coerceIn(0, 4)
        preferences.edit().putInt("onboardingStep", onboardingStep).apply()
    }

    fun finishSetup() {
        onboarding = false
        preferences.edit().putBoolean("onboardingComplete", true).apply()
    }

    fun replaySetup() {
        step(0)
        onboarding = true
    }

    fun changeAppearance(value: String) {
        appearance = value
        preferences.edit().putString("appearance", value).apply()
    }

    fun changeLanguage(value: String) {
        AppLanguage.set(context, value)
        syncGlassesLanguageIfConnected()
    }

    fun changeSyncGlassesLanguage(enabled: Boolean) {
        AppLanguage.setSyncGlassesLanguage(context, enabled)
        if (enabled) syncGlassesLanguageIfConnected()
    }

    fun syncGlassesLanguageIfConnected() {
        if (!AppLanguage.syncGlassesLanguage) return
        val s = bridge ?: return
        if (state.glasses.link.phase != LinkPhase.FULL) return
        runCatching { s.deviceSettings.syncLanguageForApp(AppLanguage.isEnglish) }
    }

    fun applyGlassesLanguage(code: String) = attempt {
        val shouldSync = AppLanguage.syncGlassesLanguage
        service().deviceSettings.language(code, syncWakeWord = shouldSync) {
            if (!AppLanguage.syncGlassesLanguage) return@language
            val next = AppLanguage.appModeForGlassesLanguage(code) ?: return@language
            if (AppLanguage.mode != next) AppLanguage.set(context, next.key)
        }
    }

    override fun onCleared() {
        bridge?.observers?.remove(observer)
        if (bound) context.unbindService(connection)
        files.shutdown()
        bridge = null
        bound = false
    }
}
