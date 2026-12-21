// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import androidx.core.content.ContextCompat
import com.moss.lens.glassly.GlasslyController
import com.moss.lens.glassly.GlasslyLink
import com.moss.lens.glassly.GlasslyWire
import org.json.JSONObject
import java.time.LocalTime

internal class BridgeService : Service() {
    inner class LocalBinder : Binder() { val service get() = this@BridgeService }
    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    val observers = mutableSetOf<() -> Unit>()
    val devices = linkedMapOf<String, RayneoConnection.Device>()
    val logs = ArrayDeque<String>()
    lateinit var settings: AppSettings; private set
    lateinit var conversations: ConversationController; private set
    lateinit var voiceTransport: GlassesVoiceTransport; private set
    lateinit var requests: GlassesRequests; private set
    /** 固件升级（0x09）。懒建，避免在 connection 就绪前引用它。 */
    private val ota: OtaController by lazy {
        OtaController(cacheDir, getExternalFilesDir(null)?.resolve("ota.log"), connection::sendFrame, ::onLog,
            // 版本确认之后再问一次身份：结论（OtaOutcome）要以这之后的应答为准。
            onCompleted = {
                otaEvidence.completed(ota.run, ota.sessionDevice)
                if (::mossFirmware.isInitialized) mossFirmware.refresh()
            })
    }
    lateinit var deviceSettings: GlassesDeviceSettings; private set
    lateinit var teleprompter: TeleprompterLibrary; private set
    lateinit var agentServer: LocalAgentServer; private set
    lateinit var recordSync: RecordSyncServer; private set
    lateinit var content: CompanionContent; private set
    private lateinit var supervisor: ConnectionSupervisor
    /** Loopback-only MCP endpoint for outside agents; 3080/3081 belong to DSH Go + the device plugin. */
    private val MCP_PORT = 3090
    val connection get() = supervisor.transport
    private lateinit var display: GlassesDisplay
    private lateinit var audio: PromptAudio
    private lateinit var voiceAudio: PromptAudio
    val navigation get() = NavigationFeed
    lateinit var agent: MobileAgent; private set
    lateinit var codex: CodexClient; private set
    var state = GlassesState(); private set
    val status get() = state.link.detail
    val ready get() = state.link.phase in setOf(LinkPhase.FULL, LinkPhase.BLE_ONLY)
    val busy get() = state.link.phase in setOf(LinkPhase.SCANNING, LinkPhase.CONNECTING, LinkPhase.RETRY_WAIT, LinkPhase.CLOSING)
    val displayStatus get() = state.displayDescription
    val audioStatus get() = state.audio.detail
    val audioLevels get() = if (voiceAudio.state.active) voiceAudio.state else audio.state
    private val events = ArrayDeque<GlassesEvent>()
    private var dispatching = false
    private var destroyed = false
    private var initialized = false
    private var foreground = false
    private var stopAfterDisconnect = false
    private var restoreTask: Runnable? = null
    private var autoClearFor: AnswerRef? = null
    private var clearAnswerTask: Runnable? = null
    private var closeTask: Runnable? = null
    private var audioOwner: Long? = null
    private var nextAnswer = 0L
    private val dshWorker = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dsh-ask").apply { isDaemon = true }
    }
    private val serviceInstance = java.util.UUID.randomUUID().toString()
    private var latestRealtimeRequest = 0L
    private val pendingAnswers = mutableMapOf<AnswerSource, AnswerPermit>()
    private data class VoiceDelivery(val ref: AnswerRef, val source: ConversationSource, val wakeId: String?)
    private var voiceReply: VoiceDelivery? = null
    private var conversationOwnsDisplay = false
    private var resumeAlwaysOn: ConversationMode? = null
    private var notificationText = ""
    private var notificationReadStatus = ""
    // Local mirror feed (3081 dsh-go-watch) — gateway-independent navigation + lyrics.
    private var mirrorFeed: MirrorFeed? = null
    @Volatile var mirrorActive = false; private set
    @Volatile private var mirrorYielded = false
    // HUD mode: same 3081 source, but painted on the teleprompter page (0x14), which is the
    // only stock page that keeps arbitrary text on screen without a 5 s preview timer.
    private var hudFeed: MirrorFeed? = null
    @Volatile var hudActive = false; private set
    /** Same frame the lens gets, painted 1:1 for the in-app mirror card. */
    @Volatile var hudPreview: android.graphics.Bitmap? = null; private set
    private var hudPreviewSig = ""
    private var hudBusy = false
    private var hudPending: String? = null
    private var hudLastPublished = ""
    private var hudLastAt = 0L
    private val HUD_MIN_GAP_MS = 1_500L
    private val hudFlush = Runnable {
        val next = hudPending ?: return@Runnable
        hudPending = null
        if (next != hudLastPublished) publishHud(next)
    }
    val mirrorLyricsEnabled: Boolean get() = mirrorFeed?.lyricsEnabled ?: true
    val mirrorNavEnabled: Boolean get() = mirrorFeed?.navEnabled ?: true
    val mirrorStatus: String get() = if (!mirrorActive) "镜屏未开启"
        else if (mirrorYielded) "麦克风会话中 · 镜屏暂让位"
        else "镜屏运行中（本地 3081）"

    // Glassly (business 0xF0): a real pixel page on the lens, so updates repaint the same
    // page instead of closing and reopening it (that is what made the mirror blink).
    private lateinit var glassly: GlasslyController
    @Volatile var glasslyActive = false; private set
    @Volatile var glasslyStatus = "镜屏未开启"; private set
    /** The latest DIAG the glasses sent; surfaced in the device page and in `glassly_status`. */
    @Volatile var glasslyDiag: GlasslyWire.Diag? = null; private set
    @Volatile var glasslyPreview: android.graphics.Bitmap? = null; private set
    lateinit var mossFirmware: MossFirmware; private set
    /** 0x06: what the glasses say they carry, and the (inferred) answer to their `type=1` asks. */
    lateinit var glassesApps: GlassesApps; private set
    private val glasslySeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val navigationObserver: () -> Unit = {
        if (notificationReadStatus != navigation.listenerState.detail) {
            notificationReadStatus = navigation.listenerState.detail
            onLog(notificationReadStatus)
        }
        dispatch(GlassesEvent.NavigationChanged(navigationSnapshot()))
    }
    private val notificationRefresh = object : Runnable {
        override fun run() {
            if (navigation.enabled) NavigationNotifications.refresh(this@BridgeService)
            content.automaticWeather()
            main.postDelayed(this, 30_000)
        }
    }
    private val audioRefresh = object : Runnable {
        override fun run() {
            audioOwner?.let { dispatch(GlassesEvent.AudioChanged(it, audio.state.coordinatorState())) }
            if (conversations.state.running) audioLevels.error?.let { conversations.transportError(it) }
            main.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        com.moss.lens.local.LocalHub.appContext = applicationContext
        com.moss.lens.local.LocalHub.liveProvider = { liveLine() }
        runCatching { com.moss.lens.local.ReminderDesk.start(this) }
        // 媒体监听必须在后台线程注册：vivo 上 getActiveSessions 会阻塞到 30 秒级，
        // 放到主线程会直接把启动卡住。
        runCatching {
            Thread({ MediaTunes.start(applicationContext) }, "media-tunes-init").start()
        }
        DshGateway.context = applicationContext
        DshGateway.purgePlaintextKey()
        supervisor = ConnectionSupervisor(this, main,
            { dispatch(GlassesEvent.LinkChanged(it)) }, { devices[it.bluetooth.address] = it; notifyUI() },
            { frame, source ->
                noteRxProtocol(frame)
                // Each handler gets its own guard: one of them throwing used to swallow the frame
                // for all the rest, so a parser fault on one protocol silently stopped the OTA
                // session, the voice transport and the display from ever seeing this frame.
                fun step(name: String, work: () -> Unit) = runCatching { work() }
                    .onFailure { onLog("眼镜消息处理失败（$name / $source）：${it.javaClass.simpleName}：${it.message}") }
                step("提词器") { teleprompter.observe(frame) }
                step("设备请求") { requests.receive(frame) }
                step("语音") { voiceTransport.receive(frame) }
                step("显示") { display.receive(frame, source) }
                if (frame.protocol == GlasslyWire.BUSINESS) {
                    step("0xF0") {
                        // 排障用：模块回包的原始字节。只留前若干条，正常运行时不再刷日志。
                        if (rxTraced < RX_TRACE_LIMIT) {
                            rxTraced++
                            onLog(
                                "GLASSLY rx kind=0x%02x len=%d hex=%s".format(
                                    frame.payload.firstOrNull()?.toInt()?.and(0xff) ?: -1,
                                    frame.payload.size,
                                    frame.payload.take(12).joinToString("") { "%02x".format(it) },
                                ),
                            )
                        }
                        if (!mossFirmware.receive(frame.payload)) glassly.receive(frame.payload)
                    }
                }
                // 0x09 只用于固件升级。
                if (frame.protocol == 0x09) step("固件升级") { ota.receive(frame) }
                // 0x06 = the glasses telling us which mini-programs they carry and asking back.
                if (frame.protocol == 0x06 && ::glassesApps.isInitialized) {
                    step("应用通道") { glassesApps.receive(frame.payload) }
                }
            }, ::onLog)
        glassly = GlasslyController(
            transport = object : GlasslyLink.Transport {
                override fun send(payload: ByteArray, rewrite: ((ByteArray, Int) -> ByteArray)?, completion: (Result<Int>) -> Unit) {
                    val seq = glasslySeq.getAndIncrement() and 0xffff
                    val body = rewrite?.invoke(payload, seq) ?: payload
                    connection.sendFrame(ProtocolCodec.frame(GlasslyWire.BUSINESS, seq, body)) { result ->
                        completion(result.map { seq })
                    }
                }
            },
            main = main,
            log = ::onLog,
            status = { glasslyStatus = it; notifyUI() },
            preview = { glasslyPreview = it; notifyUI() },
        )
        glassly.onDiag { diag ->
            glasslyDiag = diag
            onLog("GLASSLY diag len=${diag.length} source=${diag.source} entry=0x%08x ui=${diag.uiModule} reg=${diag.regRc} send=${diag.sendRc} arena=${diag.arena} free=${diag.free} largest=${diag.largest} inuse=${diag.inuse} store=${diag.storeKiB}K".format(diag.entry))
            notifyUI()
        }
        mossFirmware = MossFirmware(
            send = { payload, done ->
                val seq = glasslySeq.getAndIncrement() and 0xffff
                connection.sendFrame(ProtocolCodec.frame(GlasslyWire.BUSINESS, seq, payload)) { result ->
                    done(result.map { })
                }
            },
            log = ::onLog,
            changed = {
                // 探测有了结果：如果连着的正是刚刷完的那副眼镜，这就是那次升级的证据。
                otaEvidence.probed(mossFirmware.state)
                notifyUI()
            },
            glasslyProbe = { glassly.probeIdent() },
        )
        glassesApps = GlassesApps(
            send = { body, done ->
                val seq = glasslySeq.getAndIncrement() and 0xffff
                connection.sendFrame(ProtocolCodec.frame(0x06, seq, body)) { result -> done(result.map { }) }
            },
            log = ::onLog,
            changed = ::notifyUI,
        )
        requests = GlassesRequests(main, connection::sendFrame)
        deviceSettings = GlassesDeviceSettings(requests, ::notifyUI, { off ->
            runCatching { val next = settings.read(); next.put("wakeOffByUser", off); settings.save(next) }
        })
        deviceSettings.wakeOffByUser = runCatching { settings.read().optBoolean("wakeOffByUser", false) }.getOrDefault(false)
        content = CompanionContent(this, requests, { connection.resolvedClassicAddress?.takeIf { state.link.phase == LinkPhase.FULL } }, ::notifyUI)
        teleprompter = TeleprompterLibrary(this, requests, ::notifyUI)
        agentServer = LocalAgentServer(main, settings, ::notifyUI, {
            JSONObject().put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                .put("phoneId", nativeIdentity().getString("phoneId")).put("link", state.link.phase.name).put("display", state.displayDescription).put("conversationRunning", conversations.state.running)
        }, {
            org.json.JSONArray(conversations.repository.records.map { it.json().apply { remove("speakerSamples") } })
        }, { name, args, allowed, completion -> requests.withPermission(allowed) { executeTool(name, args, completion) } }, { agent.harness }, ::recordAPI, { logs.toList() })
        VoiceDiag.setSink { line -> logs.addLast(line); while (logs.size > 200) logs.removeFirst() }
        requests.observe = { protocol, type, body ->
            when (protocol) { 15 -> deviceSettings.observe(type, body); 22 -> content.observe(type, body) }
        }
        conversations = ConversationController(this, settings, ::notifyUI, ::conversationCapture, ::submitVoiceRequest,
            { segment, source ->
                if (source == ConversationSource.NATIVE) segment.roundId?.let { voiceTransport.asr(segment.text, it) }
            }, ::resumeBackground, { text, wake -> voiceTransport.asrPartial(text, wake) })
        recordSync = RecordSyncServer(settings, conversations.repository, conversations.recordings, main, ::notifyUI)
        if (settings.read().optBoolean("recordSyncEnabled")) recordSync.start()
        voiceAudio = PromptAudio { left, right -> conversations.accept(left, right) }
        voiceTransport = GlassesVoiceTransport(connection::sendFrame, ::nativeWake, {
            voiceAudio.stop(); voiceAudio.start(1); conversations.nextRound()
        }, { ended ->
            if (ended) conversations.stop() else { voiceAudio.stop(); conversations.endRound() }
        }, { voiceAudio.accept(it) }, { conversations.transportError(it) })
        audio = PromptAudio { left, right ->
            if (conversations.state.running && conversations.state.source == ConversationSource.REALTIME) conversations.accept(left, right)
        }
        display = GlassesDisplay(connection::sendFrame,
            { task, delay -> main.postDelayed(task, delay) }, { main.removeCallbacks(it) }, ::onLog,
            { id, signal -> dispatch(GlassesEvent.SessionSignal(id, signal)) },
            { id, packet -> if (audioOwner == id && state.session?.id == id) audio.accept(packet) },
            { dispatch(GlassesEvent.ExternalPage(it)) })
        navigation.initialize(this)
        navigation.stop()
        navigation.observers.add(navigationObserver)
        agent = MobileAgent(settings, conversations.repository, { question, answer, input -> deliverExternalVoice(question, answer, input) }, ::notifyUI, { name, args, allowed, completion -> requests.withPermission(allowed) { executeTool(name, args, completion) } }, java.io.File(filesDir, "brain_history.json"), ::localSnapshot, ::memoryNotes, { question, answer -> completed(AnswerSource.MOBILE_AGENT, question, answer) },
            streaming = { partial ->
                voiceTransport.wakeId?.let { id ->
                    voiceTransport.replyPartial(partial, runCatching { agent.question }.getOrDefault(""), id)
                }
            })
        if (settings.read().optBoolean("localAgentEnabled")) agentServer.start()
        codex = CodexClient(settings, ::notifyUI) { question, answer -> completed(AnswerSource.COMPUTER_CODEX, question, answer) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("bridge", "眼镜连接与导航", NotificationManager.IMPORTANCE_LOW))
        // MCP: the app is the capability provider; any agent is a replaceable tenant.
        // When the settings cannot be read, generating and saving a token would write back a
        // config holding nothing but that token and erase the saved API keys. So a failed read
        // gets an in-memory token instead: MCP still comes up, but the external agent has to
        // pick the real token up from the settings page once reading works again.
        val token = runCatching { mcpToken() }.getOrElse { error ->
            onLog("MCP 令牌读取失败，本次用临时令牌（不写入设置）：${error.message}")
            java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        }
        settings.readProblem?.let { onLog("设置：$it") }
        mcp = McpServer(
            port = MCP_PORT,
            token = token,
            tools = ::mcpTools,
            call = ::mcpCall,
            log = ::onLog,
        )
        if (settings.read().optBoolean("mcpEnabled", true)) {
            runCatching { mcp?.start() }
                .onSuccess { mcpError = "" }
                .onFailure {
                    // 最常见的原因：1.x 老包还在后台常驻，两边抢同一个 3090。
                    // 静默失败会让外部 Agent 一直连不上却看不出为什么，所以把原因挂到设置页。
                    mcpError = if (it is java.net.BindException) "端口 $MCP_PORT 已被占用（多半是 1.x 老包还在后台常驻，卸载它或关掉它的常驻）" else it.javaClass.simpleName
                    onLog("MCP 启动失败：$mcpError")
                }
        }
        initialized = true
        dispatch(GlassesEvent.NavigationChanged(navigationSnapshot()))
        NavigationNotifications.refresh(this)
        main.postDelayed(notificationRefresh, 30_000)
        main.postDelayed(audioRefresh, 1_000)
    }
    override fun onBind(intent: Intent): IBinder = binder

    /**
     * 后台常驻的入口：真正把服务「启动」成前台服务，而不是只靠 Activity 的绑定活着。
     * 只绑定（BIND_AUTO_CREATE）时，界面一被回收服务就散；启动 + 前台后，
     * 划掉任务卡、锁屏、切后台都不会把 Agent / MCP / 眼镜连接带走。
     */
    companion object {
        private const val ACTION_ENSURE = "ENSURE"
        private const val ACTION_STOP = "STOP"

        /** 每次连接最多记这么多条 0xF0 回包原文，够定位协议问题又不至于刷爆日志。 */
        private const val RX_TRACE_LIMIT = 40

        fun ensureRunning(context: android.content.Context) {
            val intent = Intent(context, BridgeService::class.java).setAction(ACTION_ENSURE)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stopRunning(context: android.content.Context) {
            runCatching { context.stopService(Intent(context, BridgeService::class.java)) }
        }
    }

    /**
     * 关掉「常驻」时由界面调用。stopService() 对一个仍被 Activity 绑定的服务不起作用，
     * 前台通知会一直挂着，所以这里显式把前台状态撤掉；眼镜连接不动。
     */
    fun standDown() {
        if (foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            onLog("常驻已关闭：前台服务已撤下")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            cancelAnswer(AnswerSource.MOBILE_AGENT); closeCodex()
            dispatch(GlassesEvent.StopNavigation)
            stopAfterDisconnect = true
            disconnect()
        } else {
            promoteToForeground()
        }
        // 被系统回收后自己回来：回来时 intent 可能为 null，照样把前台服务立起来。
        return START_STICKY
    }

    /** 按当前权限挑类型起前台服务；蓝牙权限没给就退化成 specialUse，不能让服务起不来。 */
    private fun promoteToForeground() {
        val bluetooth = checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val typed = if (bluetooth) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                if (PhoneLocation.allowed(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        } else 0
        val attempts = buildList {
            if (typed != 0) add(typed)
            add(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        }
        for (type in attempts) {
            val started = runCatching {
                startForeground(1, notification(), type)
                foreground = true
            }.isSuccess
            if (started) {
                if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE && !bluetooth) {
                    onLog("后台常驻已开启（未授予附近设备权限，先以待机模式运行）")
                }
                return
            }
        }
        onLog("前台常驻服务启动失败，后台可能被系统回收")
        foreground = false
    }

    /** 前台常驻是否在跑（设置页拿来显示状态）。 */
    val isForegroundRunning: Boolean get() = foreground

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户划掉任务卡：界面没了，但 Agent / MCP / 眼镜连接继续待命。
        if (!foreground) promoteToForeground()
        onLog("界面已关闭，Moss 在后台继续待命")
        super.onTaskRemoved(rootIntent)
    }

    fun enableLocationWhileVisible() {
        if (foreground && PhoneLocation.allowed(this))
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
    }

    private fun dispatch(event: GlassesEvent) {
        if (destroyed) return
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { dispatch(event) }; return }
        events.addLast(event)
        if (dispatching) return
        dispatching = true
        try {
            while (events.isNotEmpty()) {
                val event = events.removeFirst()
                when (event) {
                    is GlassesEvent.SessionSignal -> VoiceDiag.log(
                        "COORD in SessionSignal id=${event.id} ${event.signal.javaClass.simpleName} " +
                            when (val sig = event.signal) {
                                is PageSignal.Failed -> "msg=${sig.message}"
                                is PageSignal.Ended -> "msg=${sig.message}"
                                is PageSignal.Closed -> "err=${sig.error}"
                                else -> ""
                            }
                    )
                    is GlassesEvent.ExternalPage -> VoiceDiag.log("COORD in ExternalPage desc=${event.description}")
                    is GlassesEvent.SelectNavigation -> VoiceDiag.log("COORD in SelectNavigation key=${event.state.key} enabled=${event.state.enabled} frameLen=${event.state.frame?.length}")
                    else -> Unit
                }
                val transition = GlassesCoordinator.reduce(state, event)
                val previous = state
                state = transition.state
                if (previous.link.phase == LinkPhase.FULL && state.link.phase != LinkPhase.FULL) {
                    conversations.stop(); voiceTransport.disconnected(); voiceAudio.stop()
                    requests.disconnected(); deviceSettings.disconnected(); content.disconnected(); teleprompter.disconnected()
                    mossFirmware.disconnected()
                    if (::glassesApps.isInitialized) glassesApps.disconnected()
                    otaEvidence.linkDown()
                    glassly.disconnected()
                    ota.disconnected()
                    // 外部推送的许可是对着当时连着的这副眼镜给的，不带到下一副。
                    firmwareConsent.revoke()
                    // 眼镜装完固件要重启：升级会话会一直等它连回来，连接层也得一直找，
                    // 否则三次重连（约一分钟）用完后没人再连，结果只能报「安装结果未知」。
                    // 用升级会话剩下的时间，两边同时到期。
                    ota.rebootWaitLeftMs.takeIf { it > 0 }?.let(supervisor::expectAbsence)
                }
                if (previous.link.phase != LinkPhase.FULL && state.link.phase == LinkPhase.FULL) {
                    ota.connected(connection.resolvedClassicAddress)
                    content.connected()
                    deviceSettings.syncVoiceWakeForApp()
                    // 顺序有讲究：先记下连着的是哪一副，再让镜屏和固件探测都从这条连接重新问起。
                    otaEvidence.linkUp(connection.resolvedClassicAddress)
                    glassly.connected()
                    mossFirmware.connected()
                }
                if (previous.session != null && state.session == null && previous.session.mode == PageMode.PROMPT && conversations.state.running && conversations.state.source == ConversationSource.REALTIME && conversationOwnsDisplay &&
                    (state.ownership != DisplayOwnership.APP || state.intent == DisplayIntent.Idle || state.intent == DisplayIntent.Navigation || state.error != null)) {
                    conversationOwnsDisplay = false; conversations.stop()
                }
                updateAnswerClearTimer()
                if (state.displayDescription != previous.displayDescription) onLog(state.displayDescription)
                if (state.error != previous.error) VoiceDiag.log("COORD error=${state.error} ownership=${state.ownership} intent=${state.intent.javaClass.simpleName}")
                transition.effects.forEach { effect ->
                    runCatching { execute(effect) }.onFailure { error ->
                        val message = error.message ?: "眼镜操作失败"
                        onLog(message)
                        when (effect) {
                            is GlassesEffect.StartPage -> events.add(GlassesEvent.SessionSignal(effect.session.id, PageSignal.Failed(message)))
                            is GlassesEffect.UpdatePage -> events.add(GlassesEvent.SessionSignal(effect.id, PageSignal.Failed(message)))
                            is GlassesEffect.ClosePage -> events.add(GlassesEvent.SessionSignal(effect.id, PageSignal.Closed(message)))
                            is GlassesEffect.StartAudio -> events.add(GlassesEvent.AudioChanged(effect.id, AudioState(AudioPhase.FAILED, message)))
                            is GlassesEffect.FollowNavigation -> events.add(GlassesEvent.StopNavigation)
                            else -> Unit
                        }
                    }
                }
            }
        } finally { dispatching = false }
        updateNotification(); notifyUI()
        if (stopAfterDisconnect && state.link.phase == LinkPhase.DISCONNECTED && !state.disconnecting) {
            stopAfterDisconnect = false
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
    }
    private fun execute(effect: GlassesEffect) {
        when (effect) {
            is GlassesEffect.StartPage -> display.start(effect.session)
            is GlassesEffect.UpdatePage -> display.update(effect.id, effect.content)
            is GlassesEffect.ClosePage -> display.stop(effect.id)
            GlassesEffect.ResetPage -> display.reset()
            is GlassesEffect.StartAudio -> { audioOwner = effect.id; audio.start(effect.channels) }
            GlassesEffect.StopAudio -> { audioOwner = null; audio.stop() }
            is GlassesEffect.FollowNavigation -> navigation.follow(effect.key)
            GlassesEffect.StopFollowing -> navigation.stop()
            is GlassesEffect.ScheduleRestore -> {
                restoreTask?.let(main::removeCallbacks)
                restoreTask = Runnable { dispatch(GlassesEvent.RestoreAnswer(effect.id, effect.revision, effect.ref)) }
                    .also { main.postDelayed(it, 12_000) }
            }
            GlassesEffect.CancelRestore -> { restoreTask?.let(main::removeCallbacks); restoreTask = null }
            is GlassesEffect.ScheduleCloseTimeout -> {
                closeTask?.let(main::removeCallbacks)
                closeTask = Runnable { dispatch(GlassesEvent.CloseTimedOut(effect.id)) }.also { main.postDelayed(it, 1_500) }
            }
            GlassesEffect.CancelCloseTimeout -> { closeTask?.let(main::removeCallbacks); closeTask = null }
            GlassesEffect.DisconnectTransport -> supervisor.disconnect()
        }
    }

    /**
     * 只有「常驻」开着才把服务起成前台服务。用户关掉常驻之后，连眼镜、启用本机 Agent 入口
     * 都曾无条件把前台服务顶回来，等于刚关的东西又自己开了。
     */
    private fun ensureForeground() {
        val resident = runCatching { settings.read().optBoolean("alwaysOn", false) }.getOrDefault(false)
        if (resident) startForegroundService(Intent(this, BridgeService::class.java))
        else if (foreground) {
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            onLog("常驻已关闭：不再保活前台服务，界面退到后台后 Agent 会随服务一起停")
        }
    }

    fun scan() {
        check(!ready && state.link.phase != LinkPhase.CONNECTING && !state.disconnecting) { "请先断开当前连接" }
        devices.clear(); supervisor.scan()
    }
    fun connect(device: RayneoConnection.Device, bleOnly: Boolean) {
        check(!ready && !state.disconnecting) { "请先断开当前连接" }
        ensureForeground()
        dispatch(GlassesEvent.BeginConnection)
        runCatching { supervisor.connect(device, bleOnly) }.onFailure {
            supervisor.disconnect(); onLog(it.message ?: "连接失败")
        }
    }
    fun disconnect() {
        supervisor.cancelRetries()
        conversations.stop()
        dispatch(GlassesEvent.Disconnect)
    }
    fun followNavigation(key: String) {
        conversationOwnsDisplay = false
        if (conversations.state.running) conversations.stop()
        check(!state.disconnecting) { "请等待断开完成" }
        val entry = checkNotNull(navigation.entries[key]) { "该通知已消失，请在高德开始导航后刷新" }
        val frame = entry.instruction?.let { NavigationFrame.render(it.direction, it.meters, entry.title) }
            ?: NavigationFrame.status("指令暂未识别", "请查看高德")
        dispatch(GlassesEvent.SelectNavigation(NavigationState(true, key, frame)))
    }
    fun stopNavigation() = dispatch(GlassesEvent.StopNavigation)

    /** Start the local mirror screen (lyrics + navigation from 3081, no LLM gateway).
     *  Two independent feature switches; lyrics occupy the top 2 rows, navigation the bottom 3. */
    fun startHud(lyrics: Boolean = true, nav: Boolean = true, intervalMs: Long = 900L) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        if (hudFeed == null) {
            hudFeed = MirrorFeed(
                onFrame = { _, _ -> },                  // the 20x5 grid is unused in HUD mode
                post = main::post,
                onText = { text, _ -> publishHud(text) },
                onState = { root -> previewHud(root) },
            )
        }
        hudFeed!!.setFeatures(lyrics, nav)
        hudLastPublished = ""
        hudActive = true
        hudFeed!!.start(intervalMs)
        onLog("镜屏 HUD 已开启（提词器 0x14 · 歌词=$lyrics 导航=$nav）")
    }

    fun stopHud() {
        hudActive = false
        hudPreview = null
        hudPreviewSig = ""
        hudFeed?.stop()
        if (teleprompter.state.active != null) teleprompter.control("stop") { onLog("镜屏 HUD 已停止：${it.exceptionOrNull()?.message ?: "已交还显示"}") }
        onLog("镜屏 HUD 关闭")
    }

    /** Paint the very frame the glasses are showing, so the phone can show "what it looks like". */
    private fun previewHud(root: JSONObject) {
        val nav = root.optJSONObject("nav")
        val lyric = root.optJSONObject("lyric")
        val navLive = nav != null && nav.optString("status") == "active" &&
            nav.optLong("ageMs", Long.MAX_VALUE) <= 6_000L && hudFeed?.navEnabled != false
        val cur = if (hudFeed?.lyricsEnabled != false) lyric?.optString("cur").orEmpty() else ""
        val next = if (hudFeed?.lyricsEnabled != false) lyric?.optString("next").orEmpty() else ""
        val sig = "${navLive}|${nav?.optString("action")}|${nav?.optString("distText")}|${nav?.optString("road")}|$cur|$next|${voiceTransport.nativeActive}"
        if (sig == hudPreviewSig) return
        hudPreviewSig = sig
        val spec = com.moss.lens.local.HudPainter.Spec(
            nav = if (navLive) com.moss.lens.local.HudPainter.Nav(
                action = nav?.optString("action").orEmpty().ifBlank { "直行" },
                distText = nav?.optString("distText").orEmpty().ifBlank {
                    val m = nav?.optInt("distM", -1) ?: -1
                    if (m >= 1000) "%.1fkm".format(m / 1000f) else "${m}m"
                },
                road = nav?.optString("road").orEmpty(),
            ) else null,
            lyricCur = cur,
            lyricNext = next,
            voice = voiceTransport.nativeActive,
            ticker = null,
        )
        val bmp = runCatching { com.moss.lens.local.HudPainter.render(spec) }.getOrNull() ?: return
        main.post {
            hudPreview = bmp
            notifyUI()
        }
    }

    /** Republish the composed text on the teleprompter page. Publishing is heavy (a file
     *  transfer per update), so only the newest text is kept while one publish is running. */
    private fun publishHud(text: String) {
        if (!hudActive || destroyed) return
        if (text == hudLastPublished) return
        if (conversations.state.running || voiceTransport.nativeActive) { hudPending = text; return }
        if (hudBusy) { hudPending = text; return }
        val since = System.currentTimeMillis() - hudLastAt
        if (since < HUD_MIN_GAP_MS) {
            // Lyric windows change twice per line (cur, then next): coalesce the burst.
            hudPending = text
            main.removeCallbacks(hudFlush)
            main.postDelayed(hudFlush, HUD_MIN_GAP_MS - since)
            return
        }
        hudBusy = true
        val sending = text
        VoiceDiag.log("HUD publish ${sending.length} chars")
        teleprompter.showStatic("镜屏", sending) { result ->
            main.post {
                hudBusy = false
                result.onSuccess { hudLastPublished = sending; hudLastAt = System.currentTimeMillis(); VoiceDiag.log("HUD published ok") }
                    .onFailure { VoiceDiag.log("HUD publish failed: ${it.message}") }
                val next = hudPending; hudPending = null
                if (next != null && next != hudLastPublished) publishHud(next)
            }
        }
    }
    /** The 20x5-grid mirror on the stock subtitle page (0x13). Kept for comparison with the HUD. */
    fun startMirror(lyrics: Boolean = true, nav: Boolean = true, intervalMs: Long = 400L) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        if (mirrorFeed == null) {
            mirrorFeed = MirrorFeed(
                onFrame = { frame, status ->
                    // Yield the lens to an active microphone session; MirrorFeed keeps sampling
                    // underneath, so we can restore the moment the session ends.
                    if (conversations.state.running || voiceTransport.nativeActive) {
                        mirrorYielded = true
                        return@MirrorFeed
                    }
                    mirrorYielded = false
                    dispatch(GlassesEvent.MirrorFrame(frame))
                },
                post = main::post,
            )
        }
        mirrorFeed!!.setFeatures(lyrics, nav)
        mirrorActive = true
        mirrorFeed!!.start(intervalMs)
        startMirrorHeartbeat()
        onLog("镜屏已开启（歌词=$lyrics 导航=$nav · 本地 3081）")
    }

    /** The glasses subtitle page closes itself after ~4s of silence (0x13/type 3 reason 1),
     *  so re-send the current frame on a slow beat to keep the page owned. */
    private val mirrorBeat = object : Runnable {
        override fun run() {
            if (!mirrorActive || destroyed) return
            if (!mirrorYielded && state.session?.phase == PagePhase.READY) {
                val ok = runCatching { display.repaint() }.getOrDefault(false)
                val audio = runCatching { display.keepAliveAudio() }.getOrDefault(false)
                VoiceDiag.log("MIRROR heartbeat repaint=$ok silence=$audio")
                if (!ok && !audio) VoiceDiag.log("MIRROR heartbeat skipped (no written frame yet)")
            }
            main.postDelayed(this, 1_500L)
        }
    }

    private fun startMirrorHeartbeat() {
        main.removeCallbacks(mirrorBeat)
        main.postDelayed(mirrorBeat, 1_500L)
    }

    /** Toggle the two mirror features at runtime. */
    fun setMirrorFeatures(lyrics: Boolean, nav: Boolean) {
        mirrorFeed?.setFeatures(lyrics, nav)
        onLog("镜屏设置：歌词=$lyrics 导航=$nav")
    }

    fun stopMirror() {
        mirrorActive = false
        main.removeCallbacks(mirrorBeat)
        mirrorFeed?.stop()
        onLog("镜屏已关闭")
        dispatch(GlassesEvent.StopMirror)
    }

    /**
     * From the Activity: while the App is not in front the lens belongs to the stock launcher.
     *
     * Not named `setForeground`: `Service.setForeground(boolean)` is final in the framework, and a
     * collision is a LinkageError at class load — the whole App refused to start.
     */
    fun setLensForeground(value: Boolean) {
        if (::glassly.isInitialized) glassly.setForeground(value)
    }

    /**
     * Answer the 0x06 `type=1` asks. The reply shape is inferred, so this is a switch the user
     * flips and then watches the device, not something to enable silently.
     */
    fun setAppsAnswering(value: Boolean) {
        if (!::glassesApps.isInitialized) return
        glassesApps.answering = value
        onLog(
            if (value) "应用通道应答已开启（AppList push：type=2 + cmd=sync_apps + version + sync_apps[]）"
            else "应用通道应答已关闭",
        )
        notifyUI()
    }

    /** Re-probe the Moss firmware extension on demand (settings screen / MCP). */
    fun refreshMossFirmware() {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        mossFirmware.refresh()
    }

    // ---- Glassly (0xF0) persistent pixel page ---------------------------------

    /** One 540×220 page that carries navigation *and* lyrics; repaints without closing. */
    fun startGlassly(lyrics: Boolean = true, nav: Boolean = true) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        glasslyActive = true
        glassly.start(lyrics, nav)
        onLog("Glassly 镜屏开启（歌词=$lyrics 导航=$nav）")
        notifyUI()
    }

    fun setGlasslyFeatures(lyrics: Boolean, nav: Boolean) {
        glassly.setFeatures(lyrics, nav)
        onLog("Glassly 内容：歌词=$lyrics 导航=$nav")
        notifyUI()
    }

    fun stopGlassly() {
        glasslyActive = false
        glassly.stop()
        glasslyPreview = null
        onLog("Glassly 镜屏关闭")
        notifyUI()
    }

    /** Show a line of assistant text in the page body (empty clears it). */
    fun pushGlasslyLine(text: String) {
        if (glasslyActive) glassly.setAssistant(text)
    }

    /** Paints the page locally (no frame goes to the glasses) so the layout can be checked. */
    fun previewGlassly() = glassly.previewNow()

    /** Called when a voice session ends — resume the persistent mirror after yielding. */
    private fun resumeMirrorIfActive() {
        if (!mirrorActive || mirrorFeed == null) return
        main.postDelayed({
            if (mirrorActive && !conversations.state.running && !voiceTransport.nativeActive && !destroyed) {
                mirrorFeed?.forceRefresh()   // next poll re-emits the real frame
                onLog("镜屏已恢复（麦克风会话结束）")
            }
        }, 400L)
    }

    fun reopenNavigation() {
        val key = navigation.selectedKey ?: error("请先选择要跟随的高德通知")
        followNavigation(key)
    }
    fun clearDisplay() { autoClearFor = null; clearAnswerTask?.let(main::removeCallbacks); clearAnswerTask = null; dispatch(GlassesEvent.ClearDisplay) }
    fun enableAgentServer(enabled: Boolean) {
        if (enabled) {
            check(checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                "请先授予附近设备权限，再启用本机Agent入口"
            }
            agentServer.start()
            ensureForeground()
        } else agentServer.stop()
    }
    fun startTeleprompter(title: String, text: String, speed: Int, documentId: String? = null, completion: (Result<JSONObject>) -> Unit) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        conversationOwnsDisplay = false; conversations.stop(); dispatch(GlassesEvent.PauseDisplay)
        val allowed = requests.permission()
        val deadline = SystemClock.elapsedRealtime() + 2_500
        val wait = object : Runnable {
            override fun run() {
                if (!allowed() || state.link.phase != LinkPhase.FULL || state.disconnecting) { completion(Result.failure(IllegalStateException("眼镜已断开"))); return }
                if (state.session == null) {
                    val id = teleprompter.save(title, text, documentId ?: java.util.UUID.randomUUID().toString())
                    requests.withPermission(allowed) { teleprompter.start(id, speed, completion) }
                } else if (SystemClock.elapsedRealtime() < deadline) main.postDelayed(this, 50)
                else completion(Result.failure(IllegalStateException("旧显示尚未结束，请稍后重新播放")))
            }
        }; main.post(wait)
    }
    fun startConversation(mode: ConversationMode, source: ConversationSource, target: VoicePerson? = null) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        conversations.start(mode, source, target, if (source == ConversationSource.NATIVE) voiceTransport.wakeId else null)
    }
    private fun nativeWake() {
        notifyUI()
        val autoAnswer = settings.read().optBoolean("nativeAutoAnswer", true)
        VoiceDiag.log("STEP_WAKE_HOOK autoAnswer=$autoAnswer link=${state.link.phase} disconnecting=${state.disconnecting} convRunning=${conversations.state.running} convSource=${conversations.state.source}")
        if (!autoAnswer) { VoiceDiag.log("STEP_WAKE_HOOK DROP reason=autoAnswer_off"); return }
        if (state.link.phase != LinkPhase.FULL || state.disconnecting) { VoiceDiag.log("STEP_WAKE_HOOK DROP reason=link_not_full"); return }
        if (conversations.state.running) {
            if (conversations.state.source == ConversationSource.ALWAYS_ON) {
                resumeAlwaysOn = conversations.state.mode.takeUnless { conversations.state.stopping }
                val wake = voiceTransport.wakeId
                conversations.handoffForWake {
                    if (voiceTransport.nativeActive && voiceTransport.wakeId == wake && state.link.phase == LinkPhase.FULL && !state.disconnecting)
                        startConversation(ConversationMode.DAILY, ConversationSource.NATIVE)
                    else resumeBackground()
                }
                return
            }
            if (conversations.state.source != ConversationSource.NATIVE) return
            conversations.nextRound(voiceTransport.wakeId); agent.harness.cancel("route"); agent.harness.cancel("hint"); voiceAudio.stop(); voiceAudio.start(1); voiceTransport.start(ConversationSource.NATIVE)
        } else {
            try { startConversation(ConversationMode.DAILY, ConversationSource.NATIVE) }
            catch (error: Exception) { conversations.report(error.message ?: "原生接听失败") }
        }
    }
    private fun resumeBackground() {
        val mode = resumeAlwaysOn ?: return
        if (destroyed || state.disconnecting || state.link.phase != LinkPhase.FULL) { resumeAlwaysOn = null; return }
        if (voiceTransport.nativeActive || conversations.state.running) return
        resumeAlwaysOn = null
        startConversation(mode, ConversationSource.ALWAYS_ON)
    }
    private fun conversationCapture(source: ConversationSource, start: Boolean) {
        if (start) {
            when (source) {
                ConversationSource.REALTIME -> { conversationOwnsDisplay = true; dispatch(GlassesEvent.OpenStandby) }
                ConversationSource.NATIVE, ConversationSource.ALWAYS_ON -> {
                    conversationOwnsDisplay = false
                    dispatch(GlassesEvent.PauseDisplay); voiceAudio.start(1); voiceTransport.start(source)
                }
            }
        } else {
            if (source == ConversationSource.NATIVE && voiceTransport.nativeActive) resumeAlwaysOn = null
            agent.harness.cancel("route"); agent.harness.cancel("hint")
            if (source == ConversationSource.REALTIME) {
                if (conversationOwnsDisplay) dispatch(GlassesEvent.PauseDisplay)
                conversationOwnsDisplay = false
            } else { voiceAudio.stop(); voiceTransport.stop() }
            resumeMirrorIfActive()   // yield back to the persistent mirror after mic session
        }
    }
    private fun submitVoiceRequest(request: VoiceRequest): Boolean? {
        val config0 = settings.read()
        val keyLen = DshGateway.key(config0).length
        VoiceDiag.log("STEP1 submitVoiceRequest source=${request.source} wake=${request.wakeId} text=${VoiceDiag.snippet(request.text)} backfill=${request.backfill} gwEnabled=${DshGateway.enabled(config0)} keyLen=$keyLen (reachable probed in worker)")
        val identity = nativeIdentity()
        val input = JSONObject().put("source", request.source.name).put("wakeId", request.wakeId)
            .put("recordId", request.recordId).put("sourceRevision", request.sourceRevision).put("backfill", request.backfill)
            .put("contextKey", identity.getString("conversationKey"))
            // Which glasses asked. An answer that comes back after a different pair has connected
            // must not be pushed to that pair as a notification.
            .put("askedAddress", connection.resolvedClassicAddress ?: "")
        if (request.source == ConversationSource.NATIVE && !request.backfill) {
            input.put("phoneId", identity.getString("phoneId")).put("conversationKey", identity.getString("conversationKey"))
        }
        if (request.source == ConversationSource.REALTIME) {
            latestRealtimeRequest = ++nextAnswer
            input.put("serviceInstance", serviceInstance).put("displayRevision", state.revision).put("realtimeRequest", latestRealtimeRequest)
        }
        // The relay's encrypted outbox accepts work even while DSH or the network is unavailable.
        val queued = { message: String? ->
            if (message != null) conversations.report(message)
            // 补转写的文字不进任何能执行工具的链路：外部 Agent 那边同样能写待办、发通知。
            if (!request.backfill) {
                agent.harness.submit(request.text, request.context + "\n入队时刻：${java.time.ZonedDateTime.now()}（交付时由外部Agent更新当前时间）", input = input) { result ->
                    result.fold({ answer -> deliverExternalVoice(request.text, answer, input) }, { conversations.report(it.message ?: "外部Agent任务未完成") })
                }
            }
        }
        val config = settings.read()
        // 本地 Agent 优先（若用户在设置里选择 local 且填了模型 Key）：语音轮走同进程 agent loop，
        // 不经 DSH Go。失败/无正文时由 answerLocally 返回结构化错误，我们在下面的回调里明确提示并兜底。
        // backfill 是旧录音补转写出来的文字：它只该进记录，不该再进能执行工具的 Agent 循环，
        // 否则一段几小时前的会议内容会重新触发写待办、发通知、动日历。
        if ((request.source == ConversationSource.NATIVE || request.source == ConversationSource.ALWAYS_ON) && !request.backfill && agent.localAvailable()) {
            VoiceDiag.log("STEP1 voice->localBrain text=${VoiceDiag.snippet(request.text)}")
            // 逐字上屏：模型一边写一边推 t32(isFinal=false)，镜片上才会滚动。
            // 以前这里不传 onDelta，语音只能等全文写完再整块发，看起来就是"没有滚动"。
            val wake = request.wakeId.orEmpty()
            agent.answerLocally(request.text, request.context, onDelta = { partial ->
                if (partial.isNotBlank() && wake.isNotBlank()) {
                    runCatching { voiceTransport.replyPartial(partial, request.text, wake) }
                }
            }) { reply ->
                if (reply.status == "OK" && reply.answer.isNotBlank()) {
                    VoiceDiag.log("STEP2 localBrain answer len=${reply.answer.length} elapsed=${reply.totalMs}ms provider=${reply.provider}")
                    deliverExternalVoice(request.text, reply.answer, input)
                } else {
                    VoiceDiag.log("STEP2 localBrain FAIL status=${reply.status} code=${reply.errorCode} elapsed=${reply.totalMs}ms")
                    val hint = when (reply.status) {
                        "NO_TEXT_2X" -> "模型连续两轮无正文"
                        "TIMEOUT" -> "本地 Agent 超时"
                        "UNREACHABLE" -> "模型服务不可达"
                        "NO_KEY" -> "未填写模型 Key"
                        else -> "本地 Agent：${reply.errorCode.ifBlank { reply.status }}"
                    }
                    runCatching { connection.sendNotification("本地 Agent 未回答", hint.take(120)) }
                    queued("本地 Agent 未完成（$hint），已排队给外部 Agent")
                }
            }
            return true
        }
        // 眼镜上说出的每一句都先交给本机 DSH：唤醒轮（NATIVE）与全天轮（ALWAYS_ON）都走网关，
        // 只有 REALTIME 因为独占实时提示页面，仍由本机 Agent 处理。
        val toDsh = request.source == ConversationSource.NATIVE || request.source == ConversationSource.ALWAYS_ON
        if (toDsh && DshGateway.enabled(config) && DshGateway.key(config).isNotBlank()) {
            // DSH answers over its loopback gateway; one sentence at a time keeps turns ordered.
            // NOTE: reachability probe is a blocking network call — must run off the main thread.
            dshWorker.execute {
                val t0 = System.currentTimeMillis()
                VoiceDiag.log("STEP2 dshWorker start wake=${request.wakeId}")
                val result = runCatching {
                    check(DshGateway.reachable(config)) { "DSH 网关不可达" }
                    val session = DshGateway.ensureSession(config)
                    VoiceDiag.log("STEP2 session ensure id=$session wake=${request.wakeId}")
                    if (session != config.optString("dshSessionId")) {
                        val saved = settings.read(); saved.put("dshSessionId", session); settings.save(saved)
                    }
                    DshGateway.ask(config, request.text, session)
                }
                val elapsed = System.currentTimeMillis() - t0
                result.onSuccess { VoiceDiag.log("STEP2 dsh answer len=${it.length} elapsed=${elapsed}ms wake=${request.wakeId}") }
                    .onFailure { VoiceDiag.log("STEP2 dsh FAIL elapsed=${elapsed}ms wake=${request.wakeId} err=${it.javaClass.simpleName}:${it.message}") }
                main.post {
                    result.onSuccess { deliverExternalVoice(request.text, it, input) }
                        .onFailure {
                            val reason = it.message ?: it.javaClass.simpleName
                            // 沉默是最糟的失败方式：把原因推到眼镜上，用户才知道是密钥、网关还是会话的问题。
                            runCatching { connection.sendNotification("DSH 未完成", reason.take(120)) }
                            queued("DSH 未完成（$reason），已改为排队给外部 Agent")
                        }
                }
            }
            return true
        }
        if (toDsh && DshGateway.enabled(config)) {
            // 网关开着但没有密钥：明确告知，而不是静默转给外部 Agent。
            val hint = "DSH 缺 API 密钥：在 语音与记忆配置 → DSH 本机网关 填入"
            VoiceDiag.log("STEP1 no-key fallback wake=${request.wakeId}")
            runCatching { connection.sendNotification("DSH 未配置", hint) }
            queued(hint)
            return true
        }
        queued(null)
        return true
    }

    /** Health line for the settings page (blocking network call — never on the main thread). */
    fun dshDiagnose(): String = runCatching { DshGateway.diagnose(settings.read()) }.getOrElse { "读取失败：${it.message}" }
    private fun deliverExternalVoice(question: String, answer: String, input: JSONObject) {
        val source0 = input.optString("source", "ALWAYS_ON")
        val wake0 = input.optString("wakeId")
        val nativeActive0 = voiceTransport.nativeActive
        val wakeMatches0 = wake0 == voiceTransport.wakeId
        VoiceDiag.log("STEP3 deliverExternalVoice source=$source0 wake=$wake0 wakeMatches=$wakeMatches0 nativeActive=$nativeActive0 answerLen=${answer.length} answer=${VoiceDiag.snippet(answer)}")
        if (answer.isBlank()) { VoiceDiag.log("STEP3 DROP reason=blank_answer"); return }
        // 这一轮是否还在。用户已经停止收音、或已经换了下一轮唤醒，迟到的回答不该再上镜屏、
        // 也不该写进记录——否则记录里会出现一段没人听过的回答。
        val sourceForTurn = input.optString("source", "ALWAYS_ON")
        val wakeForTurn = input.optString("wakeId").takeUnless { it.isBlank() || it == "null" }
        val stillCurrent = when (sourceForTurn) {
            "NATIVE" -> wakeForTurn == null || (wakeForTurn == voiceTransport.wakeId && voiceTransport.nativeActive)
            "REALTIME" -> input.optLong("realtimeRequest") == latestRealtimeRequest
            else -> true
        }
        if (!stillCurrent) { VoiceDiag.log("STEP3 DROP reason=stale_turn source=$sourceForTurn wake=$wakeForTurn liveWake=${voiceTransport.wakeId}"); return }
        if (glasslyActive) { pushGlasslyLine(answer); VoiceDiag.log("STEP3 glassly answer pushed len=${answer.length}") }
        val id = input.optString("recordId")
        if (id.isNotBlank()) {
            conversations.repository.applyDerived(RecordDerived(id = input.optString("derivedId").ifBlank { java.util.UUID.randomUUID().toString() }, recordId = id, sourceRevision = input.optInt("sourceRevision", 1),
                kind = "analysis", text = answer, agent = "phone-local-agent"))
            conversations.refreshRecords()
        }
        val source = ConversationSource.valueOf(input.optString("source", "ALWAYS_ON"))
        val conversationKey = input.optString("conversationKey")
        if (source == ConversationSource.NATIVE && conversationKey.isNotBlank() && conversationKey != nativeIdentity().getString("conversationKey")) {
            VoiceDiag.log("STEP3 DROP reason=conversationKey_mismatch input=$conversationKey live=${nativeIdentity().getString("conversationKey")}")
            return
        }
        if (input.optString("contextKey") == nativeIdentity().getString("conversationKey")) conversations.rememberReply(question, answer)
        val wake = input.optString("wakeId").takeUnless { it.isBlank() || it == "null" }
        if (source == ConversationSource.NATIVE && wake != null && wake == voiceTransport.wakeId && voiceTransport.nativeActive) {
            VoiceDiag.log("STEP4 deliver->reply branch=BUBBLE wake=$wake")
            conversations.noteReplySent(answer.length)
            val sent = voiceTransport.reply(answer, question, wake)
            VoiceDiag.log("STEP4 reply returned=$sent wake=$wake")
        }
        else if (source == ConversationSource.REALTIME && input.optString("serviceInstance") == serviceInstance &&
            input.optLong("realtimeRequest") == latestRealtimeRequest && input.optLong("displayRevision", -1) == state.revision &&
            conversations.state.running && conversations.state.activeRecord?.id == id && conversationOwnsDisplay &&
            state.ownership == DisplayOwnership.APP && state.link.phase == LinkPhase.FULL && !state.disconnecting) {
            val ref = AnswerRef(AnswerSource.MOBILE_AGENT, input.getLong("realtimeRequest"))
            dispatch(GlassesEvent.AnswerRequested(ref))
            val permit = checkNotNull(state.answerPermit)
            autoClearFor = ref; clearAnswerTask?.let(main::removeCallbacks); clearAnswerTask = null
            dispatch(GlassesEvent.AnswerCompleted(AnswerContent(ref, question, answer), permit))
            VoiceDiag.log("STEP4 deliver branch=REALTIME")
        } else if (state.link.phase == LinkPhase.FULL && !state.disconnecting &&
            input.optString("askedAddress") == (connection.resolvedClassicAddress ?: "")) {
            connection.sendNotification("助手", answer)
            VoiceDiag.log("STEP4 deliver branch=NOTIFICATION link=${state.link.phase} (气泡通道未命中，走了通知兜底)")
        } else {
            VoiceDiag.log("STEP4 DROP reason=no_channel link=${state.link.phase} disconnecting=${state.disconnecting} asked=${input.optString("askedAddress")} live=${connection.resolvedClassicAddress ?: ""}")
        }
    }
    fun pausePrompt() { conversations.stop(); dispatch(GlassesEvent.PauseDisplay) }
    fun openStandby() = dispatch(GlassesEvent.OpenStandby)
    fun retryAudio() {
        check(state.link.phase == LinkPhase.FULL && state.session?.phase in setOf(PagePhase.LAYOUT, PagePhase.SETTLING, PagePhase.READY)) {
            "请先启动导航或实时提示，并等待眼镜确认"
        }
        dispatch(GlassesEvent.RetryAudio)
    }
    fun dismissAnswer() = dispatch(GlassesEvent.DismissAnswer)

    fun submitAnswer(source: AnswerSource, text: String, context: String = "", allowTools: Boolean = true, retainHistory: Boolean = true, forceDsh: Boolean = false) {
        if (source == AnswerSource.MOBILE_AGENT) {
            // The local in-process agent (NIM / OpenAI-compatible) does not depend on the DSH Go entry server.
            val localAgent = settings.read().optString("mobileAgentBackend", "dsh").trim().lowercase() == "local"
            if (!localAgent) check(agentServer.state.enabled) { "请先在设置的“DSH Go 与外部 Agent”启用本机入口，并启动DSH Go插件" }
        }
        when (source) {
            AnswerSource.MOBILE_AGENT -> check(!agent.running) { "请等待回答，或先停止" }
            AnswerSource.COMPUTER_CODEX -> check(codex.connected && !codex.running) { "请连接电脑并等待当前任务结束" }
        }
        autoClearFor = null; clearAnswerTask?.let(main::removeCallbacks); clearAnswerTask = null
        val ref = AnswerRef(source, ++nextAnswer)
        dispatch(GlassesEvent.AnswerRequested(ref))
        pendingAnswers[source] = checkNotNull(state.answerPermit)
        if (source == AnswerSource.MOBILE_AGENT) voiceReply = null
        try {
            when (source) {
                AnswerSource.MOBILE_AGENT -> agent.submit(text, context, allowTools, retainHistory, forceDsh)
                AnswerSource.COMPUTER_CODEX -> codex.submit(text)
            }
        } catch (error: Exception) {
            pendingAnswers.remove(source); dispatch(GlassesEvent.CancelAnswer(source)); throw error
        }
    }
    fun cancelAnswer(source: AnswerSource) {
        invalidateAnswer(source)
        when (source) {
            AnswerSource.MOBILE_AGENT -> agent.cancel()
            AnswerSource.COMPUTER_CODEX -> codex.cancel()
        }
    }
    private fun invalidateAnswer(source: AnswerSource) {
        pendingAnswers.remove(source)
        dispatch(GlassesEvent.CancelAnswer(source))
    }
    private fun nativeIdentity(reset: Boolean = false): JSONObject {
        val config = settings.read()
        var changed = false
        if (config.optString("phoneInstanceId").isBlank()) { config.put("phoneInstanceId", java.util.UUID.randomUUID().toString()); changed = true }
        if (reset || config.optString("nativeConversationKey").isBlank()) { config.put("nativeConversationKey", java.util.UUID.randomUUID().toString()); changed = true }
        if (changed) settings.save(config)
        return JSONObject().put("phoneId", config.getString("phoneInstanceId")).put("conversationKey", config.getString("nativeConversationKey"))
    }
    fun newMobileConversation() {
        val previous = nativeIdentity().getString("conversationKey")
        nativeIdentity(reset = true)
        conversations.resetAgentConversation()
        // DSH Go may not be running at all (local-brain only): never let that break "新对话".
        runCatching { agent.harness.cancelConversation(previous) }
        invalidateAnswer(AnswerSource.MOBILE_AGENT)
        agent.newConversation()   // also drops the local brain's conversation memory
    }
    fun warmBrain() { runCatching { agent.warmBrain() } }
    /** Model actually serving the last turn (fallback included). */
    fun brainModel() = runCatching { agent.servingModel }.getOrDefault("")

    // ---- MCP (Model Context Protocol) server --------------------------------------------------

    private var mcp: McpServer? = null
    private var mcpError: String = ""

    private fun mcpToken(): String {
        val c = settings.read()
        val existing = c.optString("mcpToken").trim()
        if (existing.isNotBlank()) return existing
        val fresh = java.util.UUID.randomUUID().toString().replace("-", "").take(24)
        c.put("mcpToken", fresh)
        settings.save(c)
        onLog("MCP token 已生成，可在设置页复制")
        return fresh
    }

    /** Handed to the UI so the user can paste endpoint+token into any MCP client. */
    fun mcpInfo(): JSONObject = JSONObject()
        .put("url", "http://127.0.0.1:$MCP_PORT/mcp")
        .put("token", runCatching { mcpToken() }.getOrDefault(""))
        .put("running", mcp != null)
        .put("error", mcpError)
        .put("enabled", settings.read().optBoolean("mcpEnabled", true))

    /**
     * UI-triggered tool call for the capability page. Goes through the exact same executeTool path
     * as MCP, so nothing bypasses the display arbiter, the confirm gate or the rate limiters.
     */
    fun runTool(
        name: String,
        args: JSONObject = JSONObject(),
        completion: (Result<JSONObject>) -> Unit = {},
    ) = executeTool(name, args, completion)

    private fun mcpTools(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        fun tool(name: String, desc: String, props: JSONObject = JSONObject(), required: org.json.JSONArray = org.json.JSONArray()) {
            arr.put(JSONObject().put("name", name).put("description", desc)
                .put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", required)))
        }
        // OpenAI/MCP both require [a-zA-Z0-9_-] in tool names: no dots anywhere.
        tool("nav_current", "读取当前导航：转向、剩余距离、路名（来自手机导航插件，无导航时 status=IDLE）")
        tool("lyrics_current", "读取当前歌曲与歌词当前行")
        tool("music_current", "读取正在播放的音乐：应用、歌名、歌手、专辑、进度、是否在播（来自系统 MediaSession，覆盖网易云/QQ音乐/Spotify 等）")
        tool("music_control", "控制正在播放的音乐：action = play / pause / toggle / next / prev",
            JSONObject().put("action", JSONObject().put("type", "string").put("description", "play / pause / toggle / next / prev")),
            org.json.JSONArray().put("action"))
        tool("weather_now", "按手机当前定位读实时天气：温度、天气描述、位置（Open-Meteo，不需要选城市也不需要连眼镜）")
        tool("weather_pin", "把某个城市设为天气城市并推到眼镜首页：取数、缓存、开启自动刷新（需要眼镜完整连接）",
            JSONObject().put("city", JSONObject().put("type", "string").put("description", "城市名，如 杭州")),
            org.json.JSONArray().put("city"))
        tool("weather_push", "把已缓存的天气卡重推到眼镜首页（需要眼镜完整连接）")
        // ---- 固件升级（0x09）----
        tool("firmware_push", "把指定 zip 固件包推到眼镜升级。path 省略时用应用外部目录下的 firmware.zip。会传十几分钟且不可中断，需眼镜完整连接。必须先由用户在手机「固件升级」页对同一个包点「允许外部推送一次」（10 分钟内有效，用一次即失效），否则返回 FIRMWARE_CONFIRM_REQUIRED",
            JSONObject().put("path", JSONObject().put("type", "string").put("description", "固件 zip 的绝对路径，可省略"))
                .put("version", JSONObject().put("type", "string").put("description", "内置包自动识别版本，其他包需指定版本号"))
                .put("sha256", JSONObject().put("type", "string").put("description", "可选，预检返回的整包 SHA-256"))
                .put("manifest_field", JSONObject().put("type", "string").put("description", "清单放哪个字段：json（默认，对齐官方实现）或 data"))
                .put("slice_mode", JSONObject().put("type", "string").put("description", "send（默认，真传）或 hold（只探测：收到分片请求就停下不发字节，用来验证固件是否已接受会话）"))
                .put("package_type", JSONObject().put("type", "string").put("description", "files（默认，legacy 清单逐项校验）或 zip（typed 模式：整包当一个文件传，固件自己解压，可绕开 BurnMode 校验）")))
        tool("firmware_status", "查询固件升级进度：stage（preparing/preflightSpace/transferring/installing/verifying/completed/failed）、progress、已传字节、错误。completed 只表示重启后版本号对上了；sameVersion=true 时版本号证明不了新固件已生效，以 proof（confirmed/contradicted/pending/version_only/unproven）和 outcome 为准")
        tool("firmware_version", "向眼镜查当前固件版本（0x09 type1），返回 OsVersion、应用版本与 Moss 扩展状态")
        tool("moss_firmware", "检测 Moss 固件扩展（0xF0 0x7E）：返回自定义版本、协议版本与能力位；需眼镜完整连接")
        tool("firmware_cancel", "停止本地会话，眼镜开始安装后只能停止等待版本确认")
        tool("firmware_probe", "只解压校验固件包（结构/清单/大小/MD5），不发任何帧、不需要连眼镜；上机前先跑一次",
            JSONObject().put("path", JSONObject().put("type", "string").put("description", "固件 zip 的绝对路径，可省略")))
        tool("device_state", "读取眼镜连接状态、当前显示页与导航/歌词快照")
        tool("display_line", "在眼镜镜屏推送一行文本（走本应用显示仲裁器）",
            JSONObject().put("text", JSONObject().put("type", "string").put("description", "要显示的一行")),
            org.json.JSONArray().put("text"))
        tool("display_status", "查询镜屏页是否打开、处于哪个页面")
        tool("memory_save", "写入长期记忆（用户说记住某事时）",
            JSONObject().put("text", JSONObject().put("type", "string")), org.json.JSONArray().put("text"))
        tool("memory_search", "检索长期记忆与历史记录",
            JSONObject().put("query", JSONObject().put("type", "string")), org.json.JSONArray().put("query"))
        // ---- 迁移批次：手机本地能力（不依赖眼镜） ----
        tool("todo_local_add", "在手机本地添加待办（离线可用，不写眼镜）",
            JSONObject().put("text", JSONObject().put("type", "string").put("description", "待办内容"))
                .put("due", JSONObject().put("type", "string").put("description", "可选截止时间 ISO")),
            org.json.JSONArray().put("text"))
        tool("todo_local_list", "列出手机本地未完成待办",
            JSONObject().put("limit", JSONObject().put("type", "integer").put("description", "默认20")))
        tool("todo_local_done", "把手机本地待办标记完成；id 可省，直接给 text 按内容匹配",
            JSONObject().put("id", JSONObject().put("type", "string"))
                .put("text", JSONObject().put("type", "string").put("description", "待办文字")))
        tool("calendar_today", "读手机系统日历今天的日程（需日历读权限）")
        tool("calendar_search", "按标题关键词搜索手机系统日历未来若干天",
            JSONObject().put("query", JSONObject().put("type", "string"))
                .put("days", JSONObject().put("type", "integer").put("description", "默认7，最大60")))
        tool("calendar_add", "在手机系统日历新建日程（需日历写权限，与现在相差超过400天会拒绝）",
            JSONObject().put("title", JSONObject().put("type", "string"))
                .put("start_time", JSONObject().put("type", "integer").put("description", "开始时间 Unix 秒"))
                .put("end_time", JSONObject().put("type", "integer").put("description", "可选结束时间 Unix 秒，默认开始+30分钟"))
                .put("location", JSONObject().put("type", "string")),
            org.json.JSONArray().put("title").put("start_time"))
        tool("reminder_scan", "立刻扫一遍日历提醒（20/5 分钟两档）并投进通知条")
        tool("reminder_status", "提醒后台循环状态：是否在跑、跑了几轮、累计投了几条")
        tool("reminder_debug", "用假事件验证提醒规则（inMinutes 表示多少分钟后开始）",
            JSONObject().put("events", JSONObject().put("type", "array").put("description", "如 [{title:组会, inMinutes:15}]")))
        tool("ticker_rotate", "按 6 秒一格轮播通知条：歌词 + 最近通知排队，返回这一格该显示谁",
            JSONObject().put("lyric", JSONObject().put("type", "string"))
                .put("limit", JSONObject().put("type", "integer"))
                .put("slotMs", JSONObject().put("type", "integer").put("description", "每格毫秒，默认6000")))
        tool("notify_recent", "读取本机最近捕获的通知（已过 6条/分钟限流与去重），含丢弃原因",
            JSONObject().put("limit", JSONObject().put("type", "integer").put("description", "默认5")))
        tool("notify_clear", "清空通知收件箱与计数器")
        tool("display_preview", "把一帧渲染成 540x220 PNG（存到应用外部目录），不推眼镜，用于验版式",
            JSONObject().put("nav", JSONObject().put("type", "boolean"))
                .put("action", JSONObject().put("type", "string").put("description", "左转/右转/直行/掉头/到达"))
                .put("distance", JSONObject().put("type", "string"))
                .put("road", JSONObject().put("type", "string"))
                .put("lyric", JSONObject().put("type", "string"))
                .put("next", JSONObject().put("type", "string"))
                .put("voice", JSONObject().put("type", "boolean"))
                .put("ticker", JSONObject().put("type", "string"))
                .put("name", JSONObject().put("type", "string").put("description", "文件名，默认 hud-preview")))
        tool("display_frame", "算镜屏仲裁结果（主区/通知条/遮蔽），不发帧",
            JSONObject().put("nav", JSONObject().put("type", "boolean"))
                .put("lyrics", JSONObject().put("type", "boolean"))
                .put("voice", JSONObject().put("type", "boolean"))
                .put("notify", JSONObject().put("type", "integer")))
        return arr
    }

    private val firmwareConsent = FirmwareConsent { android.os.SystemClock.elapsedRealtime() }
    /** 一次升级的结论只认「刷的那副眼镜、在那次升级之后」的回答。 */
    private val otaEvidence = OtaEvidence()

    /** 固件页：用户读完风险声明后，允许外部（MCP）把这一个包推一次，10 分钟内有效。 */
    fun allowExternalFirmwarePush(sha256: String) = firmwareConsent.allow(sha256)
    fun revokeExternalFirmwarePush() = firmwareConsent.revoke()

    /**
     * 固件页专用入口。通用 executeTool 仍不提供固件操作。
     *
     * [external] 为真表示调用来自 MCP：真正写眼镜的 firmware_push 必须先有用户在手机上给的
     * 许可（[FirmwareConsent]），并且只能推用户批准的那个包。
     */
    fun runFirmwareTool(name: String, args: JSONObject, external: Boolean = false, completion: (Result<JSONObject>) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { runFirmwareTool(name, args, external, completion) }
            return
        }
        if (destroyed) {
            completion(Result.failure(IllegalStateException("连接服务已停止")))
            return
        }
        when (name) {
            "firmware_probe", "firmware_push" -> {
                val probe = name == "firmware_probe"
                if (!probe && (state.link.phase != LinkPhase.FULL || state.disconnecting)) {
                    completion(Result.failure(IllegalStateException("眼镜未完整连接，先连上再推固件")))
                    return
                }
                val path = args.optString("path").trim().ifBlank {
                    java.io.File(getExternalFilesDir(null), "firmware.zip").absolutePath
                }
                val archive = java.io.File(path)
                if (!archive.isFile) {
                    completion(Result.failure(IllegalArgumentException("找不到固件包：$path")))
                    return
                }
                val slice = args.optString("slice_mode").trim().ifBlank { "send" }
                val format = args.optString("package_type").trim().ifBlank { "files" }
                val manifestField = args.optString("manifest_field").trim()
                if (slice !in setOf("send", "hold") || format !in setOf("files", "zip", "typed", "none", "junk")) {
                    completion(Result.failure(IllegalArgumentException("不支持的分片模式或固件包类型")))
                    return
                }
                // Diagnostic knobs only in debug builds: none/junk hand the firmware an empty
                // manifest, hold agrees the session is accepted and then sends no byte at all.
                if (!BuildConfig.DEBUG && (slice != "send" || format !in setOf("files", "zip") || manifestField == "data")) {
                    completion(Result.failure(IllegalArgumentException(
                        "slice_mode=hold、package_type=typed/none/junk 与 manifest_field=data 属于诊断参数，只在 debug 构建可用")))
                    return
                }
                // 外部推送：绑定到用户在手机上批准的那个包。OtaPackage 会拿这个哈希核对它实际
                // 复制出来的那份文件，对不上就在发任何帧之前失败。
                val begin = { sha256: String? ->
                    ota.start(
                        archive, args.optString("version"), dryRun = probe,
                        manifestAsData = manifestField == "data",
                        sliceMode = slice, packageType = format,
                        expectedSha256 = sha256,
                        deviceAddress = connection.resolvedClassicAddress,
                        onProbe = if (probe) { out -> completion(Result.success(out)) } else null,
                    )
                }
                // 许可只管一次：推送一旦开始就用掉（FirmwareConsent.spend）。
                val started = if (external && !probe) {
                    try {
                        firmwareConsent.spend(args.optString("sha256").trim(), begin)
                    } catch (refused: IllegalStateException) {
                        completion(Result.failure(refused))
                        return
                    }
                } else begin(args.optString("sha256").takeIf { it.isNotBlank() })
                if (!started) completion(Result.failure(IllegalStateException("已有固件操作进行中")))
                else if (!probe) completion(Result.success(ota.status().put("started", true)
                    .put("note", "已开始准备固件包，安装结果请查 firmware_status")))
            }
            "firmware_status" -> completion(Result.success(firmwareStatus()))
            "firmware_version" -> {
                if (state.link.phase != LinkPhase.FULL) {
                    completion(Result.failure(IllegalStateException("眼镜未完整连接")))
                    return
                }
                runCatching { ota.queryVersion() }.onFailure {
                    completion(Result.failure(it))
                    return
                }
                Thread({
                    val result = runCatching {
                        var waited = 0
                        while (ota.firmware == null && waited < 4000) { Thread.sleep(100); waited += 100 }
                        val base = ota.firmware ?: throw IllegalStateException("眼镜 4 秒内没有回报版本（type1 无应答）")
                        JSONObject(base.toString())
                            .put("appVersion", BuildConfig.VERSION_NAME)
                            .put("appVersionCode", BuildConfig.VERSION_CODE)
                            .put("moss", mossFirmware.state.toJson())
                    }
                    main.post { completion(result) }
                }, "ota-version").start()
            }
            "firmware_cancel" -> {
                ota.cancel()
                // 没有人再等这副眼镜重启了，自动重连回到平常的三次。
                supervisor.absenceOver()
                completion(Result.success(ota.status()))
            }
            else -> completion(Result.failure(IllegalArgumentException("未知固件工具：$name")))
        }
    }

    /**
     * 升级会话的状态，外加「眼镜现在到底在跑什么」。会话的 completed 只是版本号对上了；
     * 内置包和原厂同号，结论要看重连后 Glassly 通道报的身份（[OtaOutcome]）。
     */
    private fun firmwareStatus(): JSONObject {
        val status = ota.status()
        // 结论只认「刷的那副眼镜在那次升级之后」的回答，不跟着当前连着哪副眼镜变。
        val run = status.optInt("run")
        OtaOutcome.of(
            status.optString("stage"), status.optBoolean("sameVersion"), status.optString("sha256"),
            otaEvidence.answerFor(run), otaEvidence.present(run),
        )?.let {
            status.put("proof", it.proof.name.lowercase()).put("outcome", it.text)
        }
        firmwareConsent.approved()?.let {
            status.put("externalPushSha", it).put("externalPushMs", firmwareConsent.remainingMs())
        }
        return status
    }

    private fun mcpCall(name: String, args: JSONObject, completion: (Result<JSONObject>) -> Unit) {
        VoiceDiag.log("MCP call=$name")
        // LocalHub 认领它认识的所有名字（含 timer_*、toolbox_*），而且排在 MCP 自己的分派之前。
        // 只属于手机 Agent 的工具在入口按名字拒绝，避免外部 Agent 经 MCP 绕过手机上的确认。
        McpAccess.refusal(name)?.let {
            completion(Result.failure(IllegalArgumentException(it)))
            return
        }
        com.moss.lens.local.LocalHub.dispatch(name, args, applicationContext)?.let {
            completion(it); return
        }
        when (name) {
            "nav_current" -> {
                val snap = localSnapshot()
                val nav = snap.optJSONObject("nav")
                if (nav == null || nav.length() == 0) completion(Result.success(JSONObject().put("status", "IDLE")))
                else completion(Result.success(JSONObject()
                    .put("status", nav.optString("status").ifBlank { "FOLLOWING" })
                    .put("action", nav.optString("action"))
                    .put("distance", nav.optString("distText"))
                    .put("road", nav.optString("road"))
                    .put("ageMs", nav.optLong("ageMs", 0))))
            }
            "lyrics_current" -> {
                val snap = localSnapshot()
                val lyric = snap.optJSONObject("lyric")
                val song = snap.optJSONObject("song")
                completion(Result.success(JSONObject()
                    .put("song", song?.optString("title").orEmpty())
                    .put("artist", song?.optString("artist").orEmpty())
                    .put("line", lyric?.optString("cur").orEmpty())
                    .put("next", lyric?.optString("next").orEmpty())
                    .put("playing", !lyric?.optString("cur").isNullOrBlank())))
            }
            // 通用音乐：先问系统 MediaSession（任何标准播放器都能读），没有才回落到 DSH 的曲目
            "music_current" -> {
                val live = runCatching { MediaTunes.current() }.getOrNull()
                if (live != null) completion(Result.success(live.put("source", "mediasession").put("media", MediaTunes.status())))
                else {
                    val song = localSnapshot().optJSONObject("song")
                    if (song == null || song.length() == 0) {
                        completion(Result.failure(IllegalStateException(
                            "当前没有在放音乐（" + MediaTunes.status().toString() + "）")))
                    } else {
                        completion(Result.success(JSONObject()
                            .put("app", "").put("source", "dsh")
                            .put("title", song.optString("title"))
                            .put("artist", song.optString("artist"))
                            .put("album", "").put("durationMs", 0L).put("positionMs", 0L)
                            .put("playing", true)))
                    }
                }
            }
            "music_control" -> {
                val action = args.optString("action").trim()
                if (action.isBlank()) completion(Result.failure(IllegalArgumentException("action 不能为空")))
                else Thread({
                    val result = runCatching { MediaTunes.control(this@BridgeService, action) }
                    main.post { completion(result) }
                }, "music-control").start()
            }
            "firmware_push", "firmware_status", "firmware_version", "firmware_cancel", "firmware_probe" ->
                runFirmwareTool(name, args, external = true, completion = completion)
            "moss_firmware" -> {
                if (state.link.phase != LinkPhase.FULL) completion(Result.failure(IllegalStateException("眼镜未完整连接")))
                else Thread({
                    mossFirmware.refresh()
                    var waited = 0
                    while (mossFirmware.state.busy && waited < 3500) { Thread.sleep(100); waited += 100 }
                    val out = mossFirmware.state.toJson()
                        .put("appVersion", BuildConfig.VERSION_NAME)
                        .put("appVersionCode", BuildConfig.VERSION_CODE)
                    main.post { completion(Result.success(out)) }
                }, "moss-fw-tool").start()
            }
            "weather_now" -> Thread({
                val result = runCatching {
                    val raw = content.currentWeather()
                    val cur = raw.getJSONObject("current")
                    JSONObject()
                        .put("temperature", cur.optDouble("temperature_2m"))
                        .put("description", cur.optString("description"))
                        .put("unit", "°C")
                        .put("location", raw.optJSONObject("location")?.optString("name").orEmpty())
                        .put("source", "Open-Meteo")
                }
                main.post { completion(result) }
            }, "weather-now").start()
            "weather_pin" -> {
                val city = args.optString("city").trim()
                if (city.isBlank()) completion(Result.failure(IllegalArgumentException("city 不能为空")))
                else Thread({
                    val result = runCatching {
                        val hits = content.searchCities(city).optJSONArray("results")
                        check(hits != null && hits.length() > 0) { "没有找到城市：$city" }
                        val hit = hits.getJSONObject(0)
                        content.weather(hit)                    // 取数并写入 weatherCard 缓存
                        content.setAutomaticWeather(true)       // 之后每 30 分钟自动刷新
                        val pushed = content.pushWeather()
                        JSONObject()
                            .put("city", hit.optString("name"))
                            .put("latitude", hit.optDouble("latitude"))
                            .put("longitude", hit.optDouble("longitude"))
                            .put("pushed", pushed.optString("sent"))
                            .put("message", pushed.optString("message"))
                    }
                    main.post { completion(result) }
                }, "weather-pin").start()
            }
            "weather_push" -> Thread({
                val result = runCatching { content.pushWeather() }
                main.post { completion(result) }
            }, "weather-push").start()
            "device_state" -> completion(Result.success(localSnapshot().put("mcp", mcpInfo().put("token", "***"))))
            "display_line" -> executeTool("glassly_line", args, completion)
            "display_status" -> executeTool("glassly_status", args, completion)
            "memory_save" -> executeTool("memory_save", args, completion)
            "memory_search" -> executeTool("memory_search", args, completion)
            else -> completion(Result.failure(IllegalArgumentException("未知工具：$name")))
        }
    }
    /**
     * 换模型服务商时调用。原先只清 UI 上的问答，LocalBrain 的历史（含磁盘副本）留着，
     * 于是旧服务商的对话会跟着下一轮一起发给新地址。
     */
    fun clearAgent() { invalidateAnswer(AnswerSource.MOBILE_AGENT); agent.newConversation() }
    fun connectCodex() { invalidateAnswer(AnswerSource.COMPUTER_CODEX); codex.connect() }
    fun closeCodex() { invalidateAnswer(AnswerSource.COMPUTER_CODEX); codex.close() }
    fun newCodexConversation() {
        check(!codex.running) { "请先结束当前电脑任务" }
        invalidateAnswer(AnswerSource.COMPUTER_CODEX); codex.newConversation()
    }
    private fun completed(source: AnswerSource, question: String, text: String) {
        val permit = pendingAnswers.remove(source) ?: return
        val delivery = voiceReply?.takeIf { it.ref == permit.ref }
        if (text.isBlank()) {
            if (delivery != null) voiceReply = null
            if (state.answerPermit == permit) dispatch(GlassesEvent.CancelAnswer(source))
            return
        }
        if (delivery != null) {
            voiceReply = null
            conversations.rememberReply(question, text)
            if (delivery.source == ConversationSource.NATIVE) {
                if (voiceTransport.nativeActive && delivery.wakeId == voiceTransport.wakeId && delivery.wakeId != null)
                    voiceTransport.reply(text, question, delivery.wakeId)
                else if (state.link.phase == LinkPhase.FULL) connection.sendNotification("助手", text)
                return
            }
            if (delivery.source == ConversationSource.ALWAYS_ON || state.answerPermit != permit) {
                if (state.link.phase == LinkPhase.FULL) connection.sendNotification("助手", text)
                return
            }
        }
        if (text.isNotBlank()) {
            autoClearFor = permit.ref; clearAnswerTask?.let(main::removeCallbacks); clearAnswerTask = null
            dispatch(GlassesEvent.AnswerCompleted(AnswerContent(permit.ref, question, text), permit))
        }
    }
    private fun updateAnswerClearTimer() {
        val ref = autoClearFor ?: return
        if ((state.intent as? DisplayIntent.Answer)?.ref != ref || state.ownership != DisplayOwnership.APP || state.link.phase != LinkPhase.FULL) {
            autoClearFor = null; clearAnswerTask?.let(main::removeCallbacks); clearAnswerTask = null; return
        }
        val session = state.session ?: return
        if (clearAnswerTask != null || session.phase != PagePhase.READY || session.writtenContent != session.content) return
        val seconds = settings.read().optInt("answerClearSeconds", 0).coerceIn(0,3600)
        if (seconds == 0) { autoClearFor = null; return }
        val revision = state.revision; val id = session.id
        clearAnswerTask = Runnable {
            if (state.session?.id == id && state.revision == revision && (state.intent as? DisplayIntent.Answer)?.ref == ref) clearDisplay()
        }.also { main.postDelayed(it, seconds * 1000L) }
    }
    fun revealAnswer(source: AnswerSource) {
        check(state.link.phase == LinkPhase.FULL && !state.disconnecting) { "请先完整连接眼镜" }
        val (question, answer) = when (source) {
            AnswerSource.MOBILE_AGENT -> agent.question to agent.answer
            AnswerSource.COMPUTER_CODEX -> codex.question to codex.answer
        }
        require(answer.isNotBlank()) { "还没有可显示的回答" }
        dispatch(GlassesEvent.RevealAnswer(AnswerContent(AnswerRef(source, ++nextAnswer), question, answer)))
    }
    private fun navigationSnapshot() = NavigationState(navigation.enabled, navigation.selectedKey, navigation.frame)

    /** Voice turns for the Assistant screen: one row per record that has an agent (DSH) reply.
     *  Question = joined NATIVE/ALWAYS_ON segments, answer = derived(kind=analysis). No data-model change. */
    fun voiceHistory(limit: Int = 40): List<ChatRecord> = runCatching {
        conversations.repository.records
            .sortedByDescending { it.createdAt }
            .mapNotNull { rec ->
                val answer = rec.derived.filter { it.kind == "analysis" && it.text.isNotBlank() }
                    .maxByOrNull { it.updatedAt } ?: return@mapNotNull null
                val question = rec.segments.filter { it.speaker.contains("本人") || rec.channelPolicy.contains("NATIVE") }
                    .joinToString(" ") { it.text }.ifBlank { rec.segments.joinToString(" ") { it.text } }
                ChatRecord(question.take(300), answer.text, rec.createdAt, rec.source.name)
            }
            .take(limit)
    }.getOrDefault(emptyList())

    private fun recordAPI(method: String, rawPath: String, body: JSONObject): JSONObject? {
        val path = rawPath.substringBefore('?')
        val query = if (rawPath.contains('?')) rawPath.substringAfter('?').split('&').associate { row ->
            java.net.URLDecoder.decode(row.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(row.substringAfter('=', ""), "UTF-8")
        } else emptyMap()
        val args = JSONObject(body.toString()).apply { query.forEach { (key, value) -> put(key, value) } }
        val repository = conversations.repository
        return when {
            method == "GET" && path in setOf("/v1/records", "/v1/conversations") || method == "POST" && path == "/v1/records/query" ->
                JSONObject().put("items", repository.query(args.optLong("from", Long.MIN_VALUE), args.optLong("to", Long.MAX_VALUE), args.optString("recordId"), args.optString("text")))
            method == "GET" && path.startsWith("/v1/conversations/") -> JSONObject().put("items", repository.query(id = path.substringAfterLast('/')))
            method == "GET" && path == "/v1/records/people" -> JSONObject().put("items", org.json.JSONArray(repository.people.map { it.publicJson() }))
            method == "POST" && path == "/v1/records/derived" -> {
                val item = RecordDerived.parse(body)
                check(repository.applyDerived(item)) { "记录不存在" }; conversations.refreshRecords()
                JSONObject().put("item", item.json()).put("persisted", true)
            }
            method == "GET" && path == "/v1/records/sync" -> JSONObject().put("enabled", recordSync.state.enabled).put("port", recordSync.state.port)
                .put("notice", recordSync.state.notice).put("addresses", org.json.JSONArray(recordSync.addresses()))
            else -> null
        }
    }
    private fun executeTool(name: String, args: JSONObject, completion: (Result<JSONObject>) -> Unit) {
        // 手机本地能力（待办/日历/显示仲裁）先认领；它不依赖眼镜连接，眼镜不在也能用。
        com.moss.lens.local.LocalHub.dispatch(name, args, applicationContext)?.let {
            completion(it); return
        }
        when (name) {
            "navigation_status" -> completion(Result.success(JSONObject().put("following", state.navigation.enabled)
                .put("notificationPresent", navigation.selected != null).put("status", navigation.status)))
            "stop_navigation_mirroring" -> { stopNavigation(); completion(Result.success(JSONObject().put("following", false).put("gaodeNavigationChanged", false))) }
            "mirror_start" -> {
                startMirror(
                    lyrics = if (args.has("lyrics")) args.getBoolean("lyrics") else true,
                    nav = if (args.has("nav")) args.getBoolean("nav") else true,
                    intervalMs = args.optLong("intervalMs", 400L),
                )
                completion(Result.success(JSONObject().put("mirrorActive", true).put("source", "127.0.0.1:3081")))
            }
            "mirror_features" -> {
                val curL = if (args.has("lyrics")) args.getBoolean("lyrics") else true
                val curN = if (args.has("nav")) args.getBoolean("nav") else true
                setMirrorFeatures(curL, curN)
                completion(Result.success(JSONObject().put("lyrics", curL).put("nav", curN)))
            }
            "mirror_stop" -> { stopMirror(); completion(Result.success(JSONObject().put("mirrorActive", false))) }
            "glassly_start" -> {
                startGlassly(
                    lyrics = if (args.has("lyrics")) args.getBoolean("lyrics") else true,
                    nav = if (args.has("nav")) args.getBoolean("nav") else true,
                )
                completion(Result.success(JSONObject().put("glasslyActive", true).put("page", "glassly-0xf0")
                    .put("size", "540x220").put("source", "127.0.0.1:3081")))
            }
            "glassly_features" -> {
                val curL = if (args.has("lyrics")) args.getBoolean("lyrics") else true
                val curN = if (args.has("nav")) args.getBoolean("nav") else true
                setGlasslyFeatures(curL, curN)
                completion(Result.success(JSONObject().put("lyrics", curL).put("nav", curN)))
            }
            "glassly_line" -> {
                // 镜屏没开时 pushGlasslyLine 什么都不做，但这里照样回了 success，模型会以为
                // 那行字已经显示在眼镜上。
                if (!glasslyActive) completion(Result.failure(IllegalStateException("镜屏没有开启，这行字不会显示：先调用 hud_start")))
                else {
                    pushGlasslyLine(args.optString("text"))
                    completion(Result.success(JSONObject().put("glasslyActive", true).put("text", args.optString("text"))))
                }
            }
            "glassly_status" -> {
                val out = JSONObject().put("active", glasslyActive)
                    .put("status", glasslyStatus).put("pageOpen", glassly.pageOpen)
                glassly.lastDiag?.let { out.put("diag", it.toJson()) }
                completion(Result.success(out))
            }
            "glassly_preview" -> {
                previewGlassly()
                completion(Result.success(JSONObject().put("painted", true).put("note", "本地绘制，不向眼镜发帧")))
            }
            "glassly_stop" -> { stopGlassly(); completion(Result.success(JSONObject().put("glasslyActive", false))) }
            "hud_start" -> {
                startHud(
                    lyrics = if (args.has("lyrics")) args.getBoolean("lyrics") else true,
                    nav = if (args.has("nav")) args.getBoolean("nav") else true,
                    intervalMs = args.optLong("intervalMs", 900L),
                )
                completion(Result.success(JSONObject().put("hudActive", true).put("page", "teleprompter-0x14").put("source", "127.0.0.1:3081")))
            }
            "hud_stop" -> { stopHud(); completion(Result.success(JSONObject().put("hudActive", false))) }
            "voice_simulate" -> {
                val text = args.optString("text").trim()
                if (text.isBlank()) completion(Result.failure(IllegalArgumentException("text 不能为空")))
                else {
                    val wake = "sim-" + java.util.UUID.randomUUID().toString().take(8)
                    submitVoiceRequest(VoiceRequest(text, "", ConversationSource.NATIVE, wake))
                    completion(Result.success(JSONObject().put("submitted", true).put("wakeId", wake)
                        .put("source", "NATIVE").put("note", "回答无气泡可用时走通知，DSH 会话里一定可见")))
                }
            }
            "dsh_status" -> dshWorker.execute {
                val config = settings.read()
                val detail = runCatching { DshGateway.diagnose(config) }.getOrElse { "读取失败：${it.message}" }
                completion(Result.success(JSONObject().put("enabled", DshGateway.enabled(config))
                    .put("base", DshGateway.base(config)).put("keyLen", DshGateway.key(config).length)
                    .put("sessionId", config.optString("dshSessionId").trim()).put("detail", detail)))
            }
            "dsh_key" -> {
                val raw = args.optString("key").trim()
                val saved = DshGateway.saveKey(raw)
                val next = settings.read(); next.put("dshApiKey", raw); settings.save(next)
                VoiceDiag.log("STEP_GW key saved=$saved len=${raw.length}")
                completion(Result.success(JSONObject().put("saved", saved).put("keyLen", raw.length)))
            }
            "dsh_session" -> {
                val id = args.optString("sessionId").trim()
                val next = settings.read(); next.put("dshSessionId", id); settings.save(next)
                completion(Result.success(JSONObject().put("sessionId", id)))
            }
            "dsh_ask" -> {
                val text = args.optString("text").trim()
                if (text.isBlank()) completion(Result.failure(IllegalArgumentException("text 不能为空")))
                else dshWorker.execute {
                    val config = settings.read()
                    val result = runCatching {
                        check(DshGateway.reachable(config)) { "DSH 网关不可达" }
                        val session = DshGateway.ensureSession(config)
                        if (session != config.optString("dshSessionId")) {
                            val saved = settings.read(); saved.put("dshSessionId", session); settings.save(saved)
                        }
                        DshGateway.ask(config, text, session, timeoutMs = 45_000)
                    }
                    main.post {
                        result.onSuccess { answer ->
                            conversations.rememberReply(text, answer)
                            if (glasslyActive) pushGlasslyLine(answer)
                            else runCatching { connection.sendNotification("DSH", answer.take(180)) }
                            completion(Result.success(JSONObject().put("session", "ok").put("answer", answer)))
                        }.onFailure { completion(Result.failure(it)) }
                    }
                }
            }
            "show_notification" -> {
                connection.sendNotification(args.getString("title"), args.getString("body"))
                completion(Result.success(JSONObject().put("queued", true).put("visible", "unverified")))
            }
            "record_query" -> completion(Result.success(JSONObject().put("items", conversations.repository.query(args.optLong("from", Long.MIN_VALUE),
                args.optLong("to", Long.MAX_VALUE), args.optString("recordId"), args.optString("text")))))
            "record_annotate" -> {
                val item = RecordDerived.parse(args)
                check(conversations.repository.applyDerived(item)) { "记录不存在" }; conversations.refreshRecords()
                completion(Result.success(JSONObject().put("item", item.json()).put("persisted", true)))
            }
            "memory_save" -> {
                val text = args.optString("text").trim()
                if (text.isEmpty()) completion(Result.failure(IllegalArgumentException("text 不能为空")))
                else {
                    val f = java.io.File(filesDir, "brain_memory.jsonl")
                    // Same sentence twice adds nothing (and the model repeats itself after retries).
                    val dup = runCatching {
                        f.exists() && f.readLines().any { runCatching { JSONObject(it).optString("text") }.getOrDefault("") == text }
                    }.getOrDefault(false)
                    if (dup) {
                        completion(Result.success(JSONObject().put("saved", true).put("duplicate", true).put("text", text)))
                    } else {
                        java.io.FileOutputStream(f, true).use {
                            it.write((JSONObject().put("text", text).put("at", System.currentTimeMillis()).toString() + "\n").toByteArray())
                        }
                        VoiceDiag.log("BRAIN memory saved chars=${text.length}")
                        completion(Result.success(JSONObject().put("saved", true).put("text", text)))
                    }
                }
            }
            "memory_search" -> {
                val query = args.getString("query")
                // Local notes written by memory_save come first: they are what "记住 X" produced.
                val notes = runCatching {
                    java.io.File(filesDir, "brain_memory.jsonl").takeIf { it.exists() }?.readLines()
                        ?.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                        ?.filter { it.optString("text").contains(query, true) }
                        .orEmpty()
                }.getOrDefault(emptyList())
                val rows = conversations.repository.records.mapNotNull { record ->
                    val segments = record.segments.filter { it.text.contains(query, true) }
                    val memories = record.memories.filter { it.text.contains(query, true) || it.subject.contains(query, true) }
                    if (segments.isEmpty() && memories.isEmpty()) null else JSONObject().put("record_id", record.id).put("mode", record.mode.name)
                        .put("segments", org.json.JSONArray(segments.map { it.json() })).put("memories", org.json.JSONArray(memories.map { it.json() }))
                }
                completion(Result.success(JSONObject().put("notes", org.json.JSONArray(notes)).put("items", org.json.JSONArray(rows))))
            }
            "teleprompter_start" -> startTeleprompter(args.getString("title"), args.getString("text"), args.optInt("speed", 2), completion = completion)
            "teleprompter_control" -> teleprompter.control(args.getString("action"), completion)
            "teleprompter_raw" -> teleprompter.raw(args.getInt("type"), args.getString("body"), args.optLong("waitMs", 1_200), completion = completion)
            "teleprompter_replace" -> teleprompter.replace(args.getString("text"), if (args.has("seek")) args.getInt("seek") else null, completion)
            "teleprompter_seek" -> teleprompter.seek(args.optInt("pageOffset", args.getInt("offset")), args.getInt("offset"), completion)
            "display_clear" -> { check(state.session?.mode == PageMode.PROMPT && state.ownership == DisplayOwnership.APP) { "当前没有本应用拥有的实时提示页" }; clearDisplay(); completion(Result.success(JSONObject().put("queued", true))) }
            "device_read" -> requests.perform({ deviceSettings.readForTool() }, completion)
            // 这几个是只读的「看一眼」工具，实现在 MCP 层（mcpCall）。应用内按钮（宫格、功能全景）
            // 走的是 executeTool，以前落到 companion 的 tool() 上，得到「未实现的设备工具」。
            // 只放只读项；firmware_* 一律不进这条路径。
            else -> when (name) {
                "nav_current", "lyrics_current", "music_current", "weather_now" -> mcpCall(name, args, completion)
                else -> if (name.startsWith("device_")) deviceSettings.tool(name, args, completion)
                    else content.execute(name, args, completion)
            }
        }
    }
    /**
     * Local device snapshot for the fast path: nav + lyrics come from the same 127.0.0.1:3081
     * plugin the mirror screen already polls, so answering "在哪转" costs 0 tokens and ~1ms
     * instead of a 2-hop model round trip.
     */
    /**
     * 一行"眼镜现状"，给本地 agent 的状态快照用。
     *
     * 为什么不让模型自己调 device_state：连没连眼镜、屏幕上现在显示什么，是每句话都可能被问到的事实，
     * 为它多走一轮工具调用不划算。数据源和 device_state 完全一样（state.link + 3081 的 lastState），
     * 所以不会出现两份互相矛盾的缓存。
     */
    internal fun liveLine(): String = runCatching {
        val b = StringBuilder()
        b.append("眼镜：").append(when (state.link.phase) {
            LinkPhase.FULL -> "已连接（完整链路）"
            LinkPhase.BLE_ONLY -> "仅蓝牙在线，显示不通"
            LinkPhase.SCANNING -> "正在扫描"
            LinkPhase.CONNECTING -> "正在连接"
            LinkPhase.RETRY_WAIT -> "连接重试等待"
            LinkPhase.CLOSING, LinkPhase.DISCONNECTED -> "未连接"
        })
        val st = (hudFeed ?: mirrorFeed)?.lastState
        if (st == null) {
            b.append("\n导航歌词：没有数据（镜屏没开或眼镜没连，不要编造路线）")
            return@runCatching b.toString()
        }
        st.optJSONObject("nav")?.let { n ->
            val age = n.optLong("ageMs", Long.MAX_VALUE)
            val active = n.optString("status") == "active" && age <= 6_000L
            if (active) {
                val parts = listOf(n.optString("action"), n.optString("distText").ifBlank {
                    n.optInt("distM", -1).takeIf { it >= 0 }?.let { "$it 米" } ?: ""
                }, n.optString("road")).filter { it.isNotBlank() }
                if (parts.isNotEmpty()) b.append("\n导航：").append(parts.joinToString(" "))
            } else b.append("\n导航：当前没有在导航")
        }
        st.optJSONObject("lyric")?.optString("cur")?.takeIf { it.isNotBlank() }?.let {
            b.append("\n歌词：").append(it)
        }
        b.toString()
    }.getOrDefault("")

    private fun localSnapshot(): JSONObject {
        val out = JSONObject()
        runCatching {
            (mirrorFeed ?: hudFeed)?.lastState?.let { s ->
                s.optJSONObject("nav")?.let { out.put("nav", it) }
                s.optJSONObject("lyric")?.let { out.put("lyric", it) }
                s.optJSONObject("song")?.let { out.put("song", it) }
            }
        }
        // DSH 没给曲目时用系统 MediaSession 补歌名：否则"明明在放歌却说没有"。
        if (out.optJSONObject("song") == null) {
            runCatching { MediaTunes.current() }.getOrNull()?.let { live ->
                out.put("song", JSONObject()
                    .put("title", live.optString("title"))
                    .put("artist", live.optString("artist")))
            }
        }
        // 天气卡只在"配过城市"之后才存在；有就直接进快照，省掉一次工具往返。
        // 快照每轮重算，这里只读内存里的 state.weather，不触发网络。
        runCatching {
            content.cachedWeather()?.let { w ->
                out.put("weather", JSONObject()
                    .put("location", w.optString("location"))
                    .put("temp", w.optInt("temp"))
                    .put("des", w.optString("des")))
            }
        }
        out.put("link", state.link.phase.name)
        out.put("display", state.displayDescription)
        out.put("appVersion", BuildConfig.VERSION_NAME)
        out.put("appVersionCode", BuildConfig.VERSION_CODE)
        if (::mossFirmware.isInitialized) out.put("mossFirmware", mossFirmware.state.toJson())
        return out
    }

    /** Notes the user asked the assistant to keep ("记住 X"), newest last. */
    /**
     * refresh() runs on every state change, so the whole memory file used to be parsed on the
     * main thread each time a packet arrived. The stamp (mtime + length) is enough to know the
     * file has not moved since the last read.
     */
    private val brainNotesCache = java.util.concurrent.atomic.AtomicReference<Triple<Long, Long, List<String>>?>(null)

    fun brainNotes(): List<String> {
        val f = java.io.File(filesDir, "brain_memory.jsonl")
        if (!f.exists()) { brainNotesCache.set(null); return emptyList() }
        val stamp = f.lastModified() to f.length()
        brainNotesCache.get()?.let { if (it.first == stamp.first && it.second == stamp.second) return it.third }
        val notes = runCatching {
            f.readLines()
                .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                .map { it.optString("text") }
                .filter { it.isNotBlank() }
                .takeLast(50)
        }.getOrDefault(emptyList())
        brainNotesCache.set(Triple(stamp.first, stamp.second, notes))
        return notes
    }

    fun clearBrainNotes() {
        runCatching { java.io.File(filesDir, "brain_memory.jsonl").delete() }
        invalidateAnswer(AnswerSource.MOBILE_AGENT)
    }

    /**
     * Everything the user asked to remember, newest last, capped: injected into the system prompt
     * so "where did I park" works without a tool round (the model cannot guess a file path).
     */
    private fun memoryNotes(): String = runCatching {
        val f = java.io.File(filesDir, "brain_memory.jsonl")
        if (!f.exists()) "" else f.readLines()
            .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
            .map { it.optString("text") }
            .filter { it.isNotBlank() }
            .takeLast(20)
            .joinToString("\n") { "- $it" }
            .take(1_200)
    }.getOrDefault("")

    private val logFileLock = Any()

    /** 0xF0 回包原始字节的排障计数，见 RX_TRACE_LIMIT。 */
    private var rxTraced = 0

    private fun onLog(text: String) {
        android.util.Log.i("Moss", text)
        logs.addLast("${LocalTime.now().withNano(0)} $text")
        while (logs.size > 80) logs.removeFirst()
        // 真机上这家厂商的 logcat 拿不到本应用输出，没有落盘日志就只能盲调。
        runCatching {
            val dir = getExternalFilesDir(null) ?: filesDir
            val file = java.io.File(dir, "moss.log")
            synchronized(logFileLock) {
                if (file.length() > 3_000_000L) file.writeText("")
                file.appendText("${System.currentTimeMillis() % 10_000_000} $text\n")
            }
        }
        if (!dispatching) notifyUI()
    }

    /**
     * 找出 a2ui 走哪个 business：已知通道不记，没见过的连 payload 写文件。
     * 用来被动抓 a2ui 在连接状态变化时的上行消息。
     */
    private val knownProtocols = setOf(0x09, 0x0d, 0x0f, 0x10, 0x11, 0x14, 0xf0)
    private val rxCounts = java.util.concurrent.ConcurrentHashMap<Int, Int>()

    private fun noteRxProtocol(frame: ProtocolCodec.Frame) {
        val p = frame.protocol
        val n = (rxCounts[p] ?: 0) + 1
        rxCounts[p] = n
        if (p in knownProtocols) return
        val capped = if (frame.payload.size > 4096) frame.payload.copyOf(4096) else frame.payload
        val hex = capped.joinToString("") { "%02x".format(it) }
        val text = String(capped, Charsets.UTF_8).replace("\n", " ")
        val line = "RX proto=0x%02X #%d len=%d\n  text=%s\n  hex=%s".format(p, n, frame.payload.size, text, hex)
        android.util.Log.i("Moss", line)
        runCatching {
            val f = java.io.File(getExternalFilesDir(null), "rx.log")
            if (f.exists() && f.length() > 400_000) f.delete()
            f.appendText(line + "\n")
        }
    }
    private fun notifyUI() {
        if (!initialized || destroyed) return
        // The observers read a state snapshot and hand it to the UI. Running them on whichever
        // thread called notifyUI let a snapshot taken on a worker thread land after a newer one
        // the main thread had just pushed, so the screen went back to an older state.
        if (Looper.myLooper() == Looper.getMainLooper()) observers.toList().forEach { it() }
        else main.post { if (!destroyed) observers.toList().forEach { it() } }
    }
    private fun summary() = state.displayDescription + when (state.audio.phase) {
        AudioPhase.RECEIVING -> " · 收音中"
        AudioPhase.WAITING_PACKET, AudioPhase.WAITING_PCM -> " · 等待音频"
        AudioPhase.STALLED -> " · 音频已中断"
        AudioPhase.FAILED -> " · 音频错误"
        AudioPhase.STOPPED -> ""
    }
    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, BridgeService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "bridge").setSmallIcon(R.drawable.ic_stat_moss)
            .setContentTitle("Moss").setContentText(summary()).setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止服务", stop).build()).build()
    }
    private fun updateNotification() {
        if (!initialized || !foreground || stopAfterDisconnect) return
        val text = summary()
        if (text != notificationText) { notificationText = text; getSystemService(NotificationManager::class.java).notify(1, notification()) }
    }
    override fun onDestroy() {
        destroyed = true; observers.clear(); main.removeCallbacksAndMessages(null)
        mcp?.stop(); mcp = null
        ota.close()
        mirrorFeed?.stop()
        display.closeNow()
        navigation.observers.remove(navigationObserver)
        agent.close(); codex.close(); conversations.close(); agentServer.close(); recordSync.close(); requests.close(); content.close(); display.reset(); audio.close(); voiceAudio.close(); supervisor.close()
        if (::mossFirmware.isInitialized) mossFirmware.close()
        // The mirror loop is a thread of its own: without this it keeps polling 3081 and
        // holding the service after onDestroy.
        if (::glassly.isInitialized) glassly.close()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

