// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal data class VoiceRequest(val text: String, val context: String, val source: ConversationSource,
    val wakeId: String? = null, val forceDsh: Boolean = true, val recordId: String? = null, val sourceRevision: Int = 1, val backfill: Boolean = false)

/** Original channels share one frame clock; each analysis lane owns its ASR and committed cursor. */
internal class ConversationController(private val context: Context, private val settings: AppSettings,
    private val changed: () -> Unit, private val capture: (ConversationSource, Boolean) -> Unit,
    private val request: (VoiceRequest) -> Boolean?, private val transcript: (SpeechSegment, ConversationSource) -> Unit,
    private val stopped: () -> Unit, private val partial: (String, String) -> Unit = { _, _ -> }) {
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    private val battery = context.getSystemService(android.os.BatteryManager::class.java)
    private var resourcePauseReason: String? = null
    private fun resourceConstraint(): String? = when {
        power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> "设备温度较高"
        power.isPowerSaveMode -> "系统省电模式"
        battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) in 1..10 && !battery.isCharging -> "电量低于10%"
        else -> null
    }
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("conversation-processing").apply { start() }
    private val worker = Handler(thread.looper)
    private val writerThread = HandlerThread("conversation-audio-store").apply { start() }
    private val writer = Handler(writerThread.looper)
    private val inference = Executors.newSingleThreadExecutor()
    private val queuedSamples = AtomicInteger()
    // Live wake PCM queued for self learning; bounded on its own so a slow worker cannot accumulate audio jobs.
    private val learnQueued = AtomicInteger()
    @Volatile private var learnLive = false
    private var learnGap = false // writer thread only
    /** Bumped by manual profile changes; PCM captured before a bump is never learned. */
    @Volatile private var learnGeneration = 0
    val repository = ConversationRepository(context)
    val recordings = MeetingAudioStore(context)
    val modePolicy = VoiceModePolicy(context)
    @Volatile var state = ConversationState(people = repository.people, records = repository.records); private set
    @Volatile private var generation = 0
    @Volatile private var closing = false
    @Volatile private var deferredProcessing = false
    @Volatile private var savingAudio = false
    @Volatile private var replaying = false
    @Volatile private var liveBackfill = false
    @Volatile private var samples = 0L // Frames per channel, never interleaved short count.
    private var captureChannels = 0
    private var enrollmentChannel = 1
    private var resamplers = List(2) { ConversationAudio() }
    private val engines = mutableMapOf<Int, SpeakerEngine>()
    // Native wake channel 1 skips voiceprint matching; this enrollment-mode engine only harvests windows to refresh the self profile.
    private var learner: SpeakerEngine? = null
    private val learnedWindows = mutableListOf<Pair<FloatArray, Float>>()
    private val activeASR = mutableMapOf<Int, ConversationASR>()
    private data class Round(val channel: Int, val baseFrame: Long, var endFrame: Long? = null)
    private val rounds = linkedMapOf<ConversationASR, Round>()
    private val laneStarts = mutableMapOf<Int, Long>()
    private val inputThrough = mutableMapOf<Int, Long>()
    private var asrEpoch = 0
    private val summarizer = ConversationSummarizer()
    private var config = JSONObject()
    private var record: ConversationRecord? = null
    private var roundBaseMS = 0L
    private var roundId: String? = null
    /** 已经交给 agent 的那一轮；NATIVE 不会为同一轮再从后续音频帧里重开 ASR。 */
    private var deliveredRound: String? = null
    private val pendingSentences = mutableListOf<SpeechSegment>()
    private val pendingAgent = mutableListOf<SpeechSegment>()
    @Volatile private var agentContextGeneration = 0
    private var previous = emptyList<String>()
    private var previousReply = ""
    private var dispatching = false
    private var replayFailed = false
    private var replayReadComplete = false
    private var tail: MeetingAudioStore.GrowingReader? = null
    private var tailSamples = 0L
    private var drainTimeout: Runnable? = null
    // Trailing-silence flush for NATIVE voice: glasses deliver one utterance as many
    // display-line fragments. Wait until 3s of silence before merging them into one prompt.
    // Fixed 3s window from the FIRST pending fragment. Implemented as a named object so the
    // self-rearm can reference `this` without a recursive type-inference cycle.
    private val nativeFlushRunnable: Runnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val silence = now - nativeLastPendingAt
            val total = now - nativeFirstPendingAt
            // Trailing-silence debounce: 每来一段新碎片就重新数 2.5s，用户连着说完只会派发一次。
            // 但总时长封顶 8s，防止一直有零星噪声把派发无限拖住。
            if (pendingAgent.isNotEmpty() && silence < 2_500L && total < 8_000L) {
                worker.postDelayed(this, 2_500L - silence)
                VoiceDiag.log("STEP_DRAIN native wait silence=${silence}ms total=${total}ms pending=${pendingAgent.size}")
            } else {
                nativeFlushRunnableArmed = false
                VoiceDiag.log("STEP_DRAIN native FLUSH pending=${pendingAgent.size} silence=${silence}ms total=${total}ms")
                drainAgent(force = true)
            }
        }
    }
    private var nativeFlushRunnableArmed = false
    private var nativeFirstPendingAt = 0L
    private var nativeLastPendingAt = 0L
    /** 上一次计入静音计时的片段 id，用来区分"真来了新片段"和"只是被重复调用"。 */
    private var nativeLastPendingId: String? = null
    /** 上一次向眼镜发出回答的时刻，用于丢弃"自己说的话被麦克风收回来"的短句。 */
    @Volatile private var lastReplySentAt = 0L
    /** 回答预计播完的时刻：回答期间收到的识别结果不许推屏，否则会把正在播的回答顶掉。 */
    @Volatile private var lastReplyUntil = 0L
    /** 最后一次真实的识别活动（partial 或 final）。静音看门狗用它判断该不该收麦。 */
    @Volatile private var lastActivityAt = 0L
    private var idleWatchdogArmed = false
    /**
     * 静音看门狗：唤醒后如果长时间没有新的识别活动，就主动收麦。
     * 眼镜不会在用户闭嘴时主动发结束帧，ASR 会一直挂着把环境音识别成 "The." / "Yeah."，
     * 用户听到的就是"过了一会没说话，杂音反而更多"。
     */
    private val idleWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (!state.running) { idleWatchdogArmed = false; return }
            val silent = System.currentTimeMillis() - lastActivityAt
            if (activeASR.isNotEmpty() && silent > 8_000L && pendingAgent.isEmpty() && !dispatching) {
                VoiceDiag.log("STEP_IDLE silence=${silent}ms -> endRound（收麦，抑制环境音幻觉）")
                endRound()
            }
            worker.postDelayed(this, 2_000L)
        }
    }
    private var lastSummaryAt = 0L
    private var lastPublished = 0L
    private var nextBackfillAt = 0L
    private var enrollmentTarget: VoicePerson? = null
    private val manualSpeakers = mutableMapOf<String, String>()
    private var activeSummary: Triple<String, String, String>? = null
    private val summaryJobs = ArrayDeque<Triple<String, String, String>>()
    private fun engine(channel: Int): SpeakerEngine = engines.getOrPut(channel) {
        SpeakerEngine(context, { repository.people.filter { it.mergedInto == null } },
            { settings.read().optDouble("speakerThreshold", SpeakerEngine.DEFAULT_THRESHOLD.toDouble()).toFloat() }, { begin, end -> classified(channel, begin, end) })
    }
    private fun fixedSelf(channel: Int) = SpeakerChannelPolicy.fixedSelf(record!!.channelPolicy, channel) && state.mode != ConversationMode.ENROLL
    private fun lanes() = 1..(record?.audioChannels ?: 1)
    private val maintenance = object : Runnable {
        override fun run() {
            if (state.running && !closing) {
                val constraint = if (savingAudio || replaying) resourceConstraint() else null
                if (constraint != null && replaying) { replayFailed = true; deferredProcessing = true; stop() }
                else if (constraint != null) {
                    if (!deferredProcessing || liveBackfill) pauseLive(constraint)
                    resourcePauseReason = constraint
                    publish(state.copy(status = "$constraint，原音频全部声道继续保存，恢复后分别补齐"))
                } else if (resourcePauseReason != null) { resourcePauseReason = null; nextBackfillAt = 0 }
                if (System.currentTimeMillis() - lastSummaryAt > 60_000 && config.optString("memoryAutoSummary", "true") != "false") {
                    record?.takeIf { it.segments.isNotEmpty() && !it.processingPending }?.let { lastSummaryAt = System.currentTimeMillis(); enqueueSummary(it.id, "rolling") }
                }
                if (constraint == null && deferredProcessing && !liveBackfill && savingAudio && captureChannels > 0 && queuedSamples.get() == 0 && System.currentTimeMillis() >= nextBackfillAt && settings.read().optString("asrKey").isNotBlank()) resumeLive()
                drainAgent()
            } else if (!closing && state.modelReady) resumePending()
            scheduleDaySummaries(false); worker.postDelayed(this, 15_000)
        }
    }
    init { worker.post {
        try {
            engine(1)
            repository.records.filter { it.audioPending }.forEach { interrupted ->
                val id = interrupted.audioId ?: interrupted.id
                val count = recordings.recover(id)
                val channels = if (count > 0) recordings.channelCount(id) else interrupted.audioChannels
                repository.save(interrupted.copy(audioSamples = count, audioChannels = channels,
                    channelPolicy = if (interrupted.channelPolicy == "pending_actual_channels") SpeakerChannelPolicy.policy(interrupted.source, channels) else interrupted.channelPolicy,
                    audioPending = false, processingPending = count > 0,
                    endedAt = interrupted.endedAt ?: interrupted.timelineAt((count * 1000 / 16000 - 1).coerceAtLeast(0)) + 1))
            }
            publish(state.copy(modelReady = true, records = repository.records)); worker.post(maintenance)
        } catch (error: Exception) { publish(state.copy(error = "声音模型加载失败：${error.message}")) }
    } }
    fun start(mode: ConversationMode, source: ConversationSource, target: VoicePerson? = null, wakeId: String? = null) {
        check(!state.running && !closing) { "请先停止当前记录" }; check(state.modelReady) { state.error ?: "声音模型尚未准备完成" }
        val cfg = settings.read(); val token = ++generation
        learnLive = mode != ConversationMode.ENROLL && source == ConversationSource.NATIVE && cfg.optString(SelfVoiceLearning.KEY, "true") != "false"
        publish(state.copy(activeRecord = null, running = true, stopping = false, mode = mode, source = source, segments = emptyList(), error = null,
            status = if (mode == ConversationMode.ENROLL) "登记仅采集指定声道的本人声音" else if (source == ConversationSource.REALTIME) "双路保留：通道1默认本人，通道2独立识别" else if (source == ConversationSource.NATIVE) "原生唤醒：本轮默认本人" else "混合/单路音频全量识别说话人",
            enrollmentSeconds = 0f, enrollmentReady = false, enrollmentCanConfirm = false, enrollmentTotalSeconds = 0f, decodedSeconds = 0.0))
        worker.post {
            config = cfg; samples = 0; captureChannels = 0; roundBaseMS = 0; roundId = wakeId; closing = false
            liveBackfill = false; replaying = false; replayFailed = false; tail?.close(); tail = null; cancelASR()
            resourcePauseReason = if (mode == ConversationMode.ENROLL) null else resourceConstraint()
            deferredProcessing = mode != ConversationMode.ENROLL && (cfg.optString("asrKey").isBlank() && !LocalAsr.ready(context, cfg) || resourcePauseReason != null)
            android.util.Log.i("Moss", "会话开始 deferred=$deferredProcessing 本地模型=${LocalAsr.ready(context, cfg)} 资源=$resourcePauseReason 目录=${LocalAsr.folder(context, cfg)}")
            pendingSentences.clear(); pendingAgent.clear(); dispatching = false; manualSpeakers.clear(); laneStarts.clear(); inputThrough.clear()
            worker.removeCallbacks(nativeFlushRunnable); nativeFlushRunnableArmed = false
            resamplers = List(2) { ConversationAudio() }; enrollmentTarget = target
            record = ConversationRecord(mode = mode, source = source, audioAnchors = listOf(AudioAnchor(0, System.currentTimeMillis())),
                channelPolicy = "pending_actual_channels", audioPending = mode != ConversationMode.ENROLL, processingPending = deferredProcessing)
            savingAudio = mode != ConversationMode.ENROLL
            if (savingAudio) record = repository.save(record!!)
            main.post { if (token == generation && state.running) {
                try { capture(source, true) } catch (error: Exception) { fail(error.message ?: "收音启动失败", token) }
            } }
        }
    }
    private fun prepareChannels(channels: Int, recovering: Boolean = false) {
        enrollmentChannel = if (config.optInt("audioChannel", 1) == 2 && channels == 2) 2 else 1
        val old = record!!
        val policy = if (recovering) old.channelPolicy else SpeakerChannelPolicy.policy(state.source, channels)
        record = old.copy(audioChannels = channels, channelPolicy = policy)
        if (policy != SpeakerChannelPolicy.FULL_SPEAKER && state.mode != ConversationMode.ENROLL) repository.ensureSelf()
        val needed = if (state.mode == ConversationMode.ENROLL) listOf(enrollmentChannel) else (1..channels).filterNot(::fixedSelf)
        engines.keys.filter { it !in needed }.toList().forEach { engines.remove(it)?.close() }
        needed.forEach { channel -> engine(channel).reset(laneStarts[channel]?.times(1000)?.div(16000) ?: 0,
            meeting = true, enrollment = state.mode == ConversationMode.ENROLL, labelPrefix = "c$channel:R$asrEpoch-") }
        // Load the learner with the channels, not inside the first wake round's audio path.
        if (learningSelf()) learner()
        saveRecord()
    }
    fun accept(left: ShortArray, right: ShortArray) {
        if (!state.running || closing || replaying) return
        // Snapshot at arrival: PCM captured before a manual profile change must not be learned after it.
        val learning = learnGeneration
        val token = generation
        writer.post {
            if (token != generation) return@post
            val count = if (right.isEmpty()) 1 else 2
            try {
                if (captureChannels == 0) {
                    captureChannels = count
                    if (savingAudio) recordings.start(record!!.id, count)
                    worker.post { if (token == generation) prepareChannels(count) }
                }
                check(captureChannels == count) { "收音声道在同一记录内发生变化，请重新开始记录" }
                val pcm = ConversationPCM(if (count == 2) listOf(resamplers[0].convert(left), resamplers[1].convert(right)) else listOf(resamplers[0].convert(left)))
                val start = samples
                if (savingAudio) recordings.appendChannels(pcm)
                samples += pcm.frames
                // Self learning follows the live wake audio itself, so a missing ASR key or backlog does not starve it.
                if (learnLive && learnQueued.get() >= 30 * 16000) learnGap = true
                else if (learnLive) {
                    // A dropped stretch splits utterances: the learner closes the current one before continuing.
                    val lane = pcm.channels[0]; val gap = learnGap; learnGap = false; learnQueued.addAndGet(lane.size)
                    worker.post {
                        try {
                            if (token == generation && learning == learnGeneration && learningSelf()) {
                                if (gap) learner?.let { it.flush(); harvest(it); it.reset(enrollment = true) }
                                learnFrom(lane)
                            }
                        } finally { learnQueued.addAndGet(-lane.size) }
                    }
                }
                val queued = queuedSamples.addAndGet(pcm.frames)
                if (queued > 240_000 && savingAudio) deferredProcessing = true
                if (deferredProcessing || liveBackfill) {
                    queuedSamples.addAndGet(-pcm.frames)
                    if (!liveBackfill && System.currentTimeMillis() - lastPublished > 1_000) worker.post { markPending("全部声道原音频已保存，稍后分别补齐") }
                } else worker.post {
                    try { if (token == generation && !deferredProcessing) process(pcm, start) }
                    catch (error: Exception) { if (savingAudio) pauseLive(error.message ?: "语音处理等待补齐") else fail(error.message ?: "登记失败", token) }
                    finally { queuedSamples.addAndGet(-pcm.frames) }
                }
                if (System.currentTimeMillis() - lastPublished > 1_000) { lastPublished = System.currentTimeMillis(); publish(state.copy(decodedSeconds = samples / 16000.0)) }
            } catch (error: Exception) { fail(error.message ?: "原音频保存失败", token) }
        }
    }
    private fun process(pcm: ConversationPCM, startFrame: Long) {
        if (state.mode == ConversationMode.ENROLL) {
            engine(enrollmentChannel).accept(pcm.channels[enrollmentChannel - 1])
            val result = engine(enrollmentChannel).enrollment()
            publish(state.copy(enrollmentSeconds = result.seconds, enrollmentReady = result.ready, enrollmentCanConfirm = result.confirmationVectors.isNotEmpty(),
                enrollmentTotalSeconds = result.totalSeconds, status = result.message)); return
        }
        pcm.channels.forEachIndexed { index, data ->
            val channel = index + 1
            val first = ((laneStarts[channel] ?: (roundBaseMS * 16)) - startFrame).coerceIn(0, data.size.toLong()).toInt()
            if (first == data.size) return@forEachIndexed
            val begin = startFrame + first; val selected = if (first == 0) data else data.copyOfRange(first, data.size)
            // 一句话交付给 agent 之后就不要再从后续音频帧里重开一轮：眼镜在 t5 final 之后仍会继续送
            // 麦克风数据，旧逻辑每帧都因为 activeASR 已清空而重开 ASR，把同一段语音再识别一遍，
            // 于是同一条气泡里出现"那你开始讲吧。…那你开声"这类重复/倒退片段。
            // 新的一句在固件侧总是伴随新的唤醒（新 wakeId），届时 deliveredRound 会被清掉。
            if (activeASR[channel] == null && !(state.source == ConversationSource.NATIVE && deliveredRound == roundId)) startASR(channel, begin)
            activeASR[channel]?.append(selected)
            inputThrough[channel] = startFrame + data.size
            if (!fixedSelf(channel)) engine(channel).accept(selected)
        }
        drainSentences()
    }
    private fun learningSelf() = record?.channelPolicy == SpeakerChannelPolicy.NATIVE_SELF && state.mode != ConversationMode.ENROLL &&
        !replaying && config.optString(SelfVoiceLearning.KEY, "true") != "false"
    private fun learner(): SpeakerEngine = learner ?: SpeakerEngine(context, { emptyList() }, { SpeakerEngine.DEFAULT_THRESHOLD }, { _, _ -> })
        .also { it.reset(enrollment = true); learner = it }
    /** A manual profile change invalidates speech buffered before it. */
    private fun discardLearning() { learnGeneration++; learnedWindows.clear(); learner?.reset(enrollment = true) }
    private fun learnFrom(data: FloatArray) { val engine = learner(); engine.accept(data); harvest(engine) }
    /** Enrollment evidence is a bounded rolling window, so windows move out as soon as they appear. */
    private fun harvest(engine: SpeakerEngine) {
        engine.evidence.forEach { e -> e.embedding?.let { learnedWindows += it to (e.endMS - e.beginMS) / 1000f } }
        engine.evidence.clear()
    }
    /** Called once a wake round's audio is complete; ASR delivery never waits for it. */
    private fun learnSelf() {
        val engine = learner ?: return
        engine.flush(); harvest(engine); engine.reset(enrollment = true)
        if (learnedWindows.isEmpty()) return
        val windows = learnedWindows.toList(); learnedWindows.clear()
        try { repository.learnSelf(windows); publish(state.copy(people = repository.people)) }
        catch (error: Exception) { publish(state.copy(error = "自动更新本人声音失败：${error.message}")) }
    }
    private fun cancelASR() {
        asrEpoch++; rounds.keys.forEach { it.cancel() }; rounds.clear(); activeASR.clear()
    }
    private fun startASR(channel: Int, baseFrame: Long) {
        val token = generation; val epoch = asrEpoch; val wake = roundId
        val info = Round(channel, baseFrame)
        android.util.Log.i("Moss", "ASR 轮启动 channel=$channel key=${config.optString("asrKey").isBlank()} 本地=${LocalAsr.ready(context, config)}")
        VoiceDiag.log("STEP_ASR_ROUND_START channel=$channel localReady=${LocalAsr.ready(context, config)} wake=$wake")
        lateinit var round: ConversationASR
        val onSentence: (String, Long, Long, String, List<SpeechWord>) -> Unit = { text, begin, end, _, words -> worker.post {
            if (token == generation && epoch == asrEpoch && state.running) {
                val base = baseFrame * 1000 / 16000
                val id = "${record!!.id}:c$channel:${base + begin}:${base + end}"
                pendingSentences.removeAll { it.id == id }
                pendingSentences += SpeechSegment(id, base + begin, base + end, text, roundId = wake, sourceChannel = channel,
                    words = words.map { it.copy(beginMS = base + it.beginMS, endMS = base + it.endMS) })
                drainSentences()
            }
        } }
        val onFailed: (String) -> Unit = { message -> worker.post {
            rounds.remove(round)
            if (token != generation || epoch != asrEpoch) return@post
            if (activeASR[channel] === round) activeASR.remove(channel)
            if (replaying) { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; stop() }
            // drainTimeout != null：stop() 的保存步骤已经跑完，正在等各路转写。还没跑完时不在这里收尾，
            // 否则这里收一次、保存步骤跑完再收一次（录音还没写完就先宣布结束）。
            else { pauseLive("通道$channel：$message"); if (closing && drainTimeout != null) completeStop() }
        } }
        val onCompleted: () -> Unit = { worker.post {
            rounds.remove(round)
            if (token == generation && epoch == asrEpoch) {
                drainSentences()
                val end = info.endFrame
                val localEnd = if (fixedSelf(channel)) inputThrough[channel] ?: 0 else engine(channel).analyzedThroughMS * 16
                if (end != null && localEnd >= end && pendingSentences.none { it.sourceChannel == channel && it.endMS * 16 <= end }) commitCursor(channel, end)
                if (closing && rounds.isEmpty() && drainTimeout != null) completeStop()
                else if (activeASR[channel] === round) { activeASR.remove(channel); if (liveBackfill) pauseLive("通道$channel 本轮结束，稍后继续追赶") }
                drainAgent()
            }
        } }
        val onPartial: (String) -> Unit = { text -> if (wake != null) worker.post {
            if (token == generation && epoch == asrEpoch && state.running && !replaying) {
                lastActivityAt = System.currentTimeMillis()
                VoiceDiag.log("STEP_ASR_ENGINE partial text=${VoiceDiag.snippet(text)} wake=$wake")
                main.post { if (token == generation && state.running && !replaying) partial(text, wake) }
            }
        } }
        round = ConversationASR(config, onSentence, onFailed, onCompleted,
            local = if (config.optString("asrKey").isBlank())
                LocalAsr(context, config, onSentence, onFailed, onCompleted, onPartial) else null,
            denoiser = SpeechDenoiser(context))
        rounds[round] = info; activeASR[channel] = round; round.start()
        lastActivityAt = System.currentTimeMillis()
        if (!idleWatchdogArmed) { idleWatchdogArmed = true; worker.postDelayed(idleWatchdog, 2_000L) }
    }
    private fun commitCursor(channel: Int, frames: Long) {
        val old = record ?: return
        record = old.copy(processingCursors = old.processingCursors + (channel.toString() to maxOf(old.completedFrames(channel), frames)))
        saveRecord()
    }
    private fun finishRounds() {
        activeASR.forEach { (channel, round) -> rounds[round]?.let { it.endFrame = inputThrough[channel] ?: it.baseFrame }; round.finish() }
        activeASR.clear()
    }
    fun nextRound(wakeId: String? = null) {
        val token = generation; val receivedAt = System.currentTimeMillis()
        writer.post { val base = samples; worker.post {
            if (token != generation || !state.running || closing) return@post
            record = record?.let { it.copy(audioAnchors = it.audioAnchors.filter { a -> a.offsetMS != base / 16 } + AudioAnchor(base / 16, receivedAt)) }; saveRecord()
            learnSelf()
            // A round opened while only the cloud key was missing stays deferred forever;
            // now that the offline model is on disk the live lane must run without a key.
            if (deferredProcessing && resourcePauseReason == null && config.optString("asrKey").isNotBlank()) deferredProcessing = false
            if (deferredProcessing && resourcePauseReason == null && LocalAsr.ready(context, config)) {
                deferredProcessing = false
                record = record?.copy(processingPending = false)
            }
            if (liveBackfill) return@post
            engines.values.forEach { it.beginRound(base / 16) }; drainSentences(); finishRounds(); roundId = wakeId; roundBaseMS = base / 16
            deliveredRound = null
            lanes().forEach { laneStarts[it] = base }
        } }
    }
    fun endRound() { writer.post { worker.post {
        if (state.running && !closing) learnSelf()
        if (state.running && !closing && !liveBackfill) { engines.values.forEach { it.flush() }; drainSentences(); finishRounds(); drainAgent() }
    } } }
    fun transportError(message: String) = fail(message, generation)
    fun report(message: String) { publish(state.copy(error = message)) }
    private fun classified(channel: Int, begin: Long, end: Long) {
        if (state.mode == ConversationMode.ENROLL) return
        val old = record ?: return
        val source = engines[channel] ?: return
        val mapping = old.speakerPeople.toMutableMap()
        source.speakerSamples().forEach { (label, vectors) -> if (label !in mapping) {
            val evidence = source.evidence.firstOrNull { it.speaker == label && it.embedding != null && !it.mixed }
            val match = evidence?.let { source.assignment(it.beginMS, it.endMS) }
            mapping[label] = match?.personId ?: repository.rememberUnnamed(vectors).id
        } }
        record = old.copy(speakerPeople = mapping, speakerSamples = old.speakerSamples + source.speakerSamples())
    }
    private fun drainSentences() {
        val ready = pendingSentences.filter { sentence ->
            val channel = sentence.sourceChannel
            sentence.endMS * 16 <= if (fixedSelf(channel)) inputThrough[channel] ?: 0 else engine(channel).analyzedThroughMS * 16
        }.sortedWith(compareBy({ it.beginMS }, { it.sourceChannel }))
        pendingSentences.removeAll(ready.toSet())
        ready.forEach { sentence ->
            val channel = sentence.sourceChannel; val channelSelf = fixedSelf(channel)
            val self = if (channelSelf) repository.ensureSelf() else null
            val groups = mutableListOf<SpeechSegment>()
            val precise = sentence.words.isNotEmpty() && sentence.words.joinToString("") { it.text } == sentence.text && sentence.words.all { it.endMS > it.beginMS }
            val units = if (precise) sentence.words.mapIndexed { i, word -> sentence.copy(id = "${sentence.id}:$i", text = word.text, beginMS = word.beginMS, endMS = word.endMS, words = listOf(word)) } else listOf(sentence)
            units.forEach { unit ->
                val match = if (channelSelf) SpeakerEngine.Assignment(speaker = "c1:本人", personId = self!!.id, stable = true,
                    reason = if (record!!.channelPolicy == SpeakerChannelPolicy.NATIVE_SELF) "原生唤醒策略：默认本人" else "双通道策略：通道1默认本人")
                    else engine(channel).assignment(unit.beginMS, unit.endMS, wordLevel = precise)
                val manual = manualSpeakers[match.speaker]
                val person = manual ?: match.personId ?: record!!.speakerPeople[match.speaker].takeIf { match.stable && !match.mixed }
                val basis = when { manual != null -> "manual"; channelSelf -> SpeakerChannelPolicy.selfBasis(record!!.channelPolicy); match.mixed -> "mixed"; person != null -> "voiceprint"; else -> "unknown" }
                val attributed = unit.copy(speaker = if (match.mixed) "c$channel:混合" else match.speaker, personId = if (match.mixed) null else person,
                    stable = match.stable, mixed = match.mixed, candidates = match.candidates, matchScore = match.score, matchReason = match.reason, identityBasis = basis,
                    timelineAt = record!!.timelineAt(unit.beginMS), timelineEndAt = record!!.timelineAt((unit.endMS - 1).coerceAtLeast(unit.beginMS)) + 1,
                    timeBasis = if (record!!.audioAnchors.isEmpty()) "legacy-estimate" else "received", processingMode = if (replaying || liveBackfill) "backfill" else "live")
                val last = groups.lastOrNull()
                if (precise && last != null && last.speaker == attributed.speaker && last.personId == attributed.personId && last.mixed == attributed.mixed && record!!.anchorAt(last.beginMS) == record!!.anchorAt(attributed.beginMS))
                    groups[groups.lastIndex] = last.copy(text = last.text + attributed.text, endMS = attributed.endMS, words = last.words + attributed.words, timelineEndAt = attributed.timelineEndAt)
                else groups += attributed
            }
            groups.forEach { segment ->
                val old = record!!
                if (old.segments.none { it.id == segment.id }) {
                    record = old.copy(segments = (old.segments + segment).sortedWith(compareBy({ it.beginMS }, { it.sourceChannel })), summaryStale = true,
                        processingPending = replaying || old.processingPending,
                        processingCursors = old.processingCursors + (channel.toString() to maxOf(old.completedFrames(channel), segment.endMS * 16)))
                    saveRecord()
                    val token = generation; val source = state.source
                    if (!replaying) main.post { if (token == generation && state.running) transcript(segment, source) }
                    if (source != ConversationSource.NATIVE || segment.roundId == roundId) {
                        lastActivityAt = System.currentTimeMillis()
                        if (source == ConversationSource.NATIVE && isEcho(segment.text)) {
                            VoiceDiag.log("STEP_DRAIN DROP reason=echo text=${VoiceDiag.snippet(segment.text)}")
                        } else pendingAgent += segment
                    }
                }
            }
        }
        // NATIVE is debounced inside drainAgent(): each new fragment rearms a 3s trailing-silence
        // timer, so all display-line fragments of one utterance merge into a single DSH prompt.
        drainAgent()
    }
    private fun saveRecord() {
        val old = record ?: return
        if (old.mode != ConversationMode.ENROLL) record = repository.save(old)
        publish(state.copy(segments = record!!.segments, records = repository.records, people = repository.people, activeRecord = record))
    }
    private fun drainAgent(force: Boolean = false) {
        // nativeFlushRunnable is only for NATIVE; it is created before this method in source but
        // references it lazily through the Runnable body, so this is safe.
        if (!force && state.source == ConversationSource.NATIVE && pendingAgent.isNotEmpty()) {
            val now = System.currentTimeMillis()
            // 只有真的来了新片段才重置静音计时。
            // drainAgent() 会被 addSentence、onSentence、maintenance 多处高频调用，
            // 无条件重置会把 2.5s 窗口永久往后推，一直拖到 8s 上限才派发——
            // 日志里同一句话刷了几十次 EXTEND、total 拉到 9870ms 才 FLUSH，用户感觉"说完要等很久"。
            val newest = pendingAgent.last().id
            if (newest != nativeLastPendingId) {
                nativeLastPendingId = newest
                nativeLastPendingAt = now
            }
            if (!nativeFlushRunnableArmed) {
                nativeFirstPendingAt = now
                nativeFlushRunnableArmed = true
                worker.postDelayed(nativeFlushRunnable, 2_500L)
                VoiceDiag.log("STEP_DRAIN NATIVE window START pending=${pendingAgent.size}")
            }
            return
        }
        if (force) {
            // Timer fired: disarm and clear any pending delayed post.
            worker.removeCallbacks(nativeFlushRunnable); nativeFlushRunnableArmed = false
        }
        if (dispatching || pendingAgent.isEmpty() || (!force && !state.running)) {
            if (pendingAgent.isNotEmpty()) VoiceDiag.log("STEP_DRAIN blocked dispatching=$dispatching running=${state.running} force=$force pending=${pendingAgent.size} source=${state.source}")
            return
        }
        if (state.source == ConversationSource.ALWAYS_ON && !liveBackfill && !replaying && rounds.isNotEmpty()) return
        // ASR 幻觉过滤：环境音会被识别成 "Yeah." / "Yeah.." / "The." 这类碎片，
        // 派发下去就会得到一段莫名其妙的回答（用户感知为"杂音"）。整段都是噪声才丢，混有实词照常处理。
        val joinedText = pendingAgent.joinToString(" ") { it.text }
        if (isNoiseUtterance(joinedText)) {
            VoiceDiag.log("STEP_DRAIN DROP reason=noise text=${VoiceDiag.snippet(joinedText)}")
            pendingAgent.clear()
            return
        }
        val input0 = pendingAgent.toList()
        // 幻觉混在真话中间时整段不能丢，只能逐句剔掉碎片再送模型。
        val input = input0.map { it.copy(text = stripNoise(it.text)) }.filter { it.text.isNotBlank() }
        if (input.isEmpty()) {
            VoiceDiag.log("STEP_DRAIN DROP reason=all_fragments text=${VoiceDiag.snippet(joinedText)}")
            pendingAgent.clear()
            return
        }
        if (input.size < input0.size || input.any { it.text.length < 4 }) {
            VoiceDiag.log("STEP_DRAIN cleaned from=${input0.size} to=${input.size} text=${VoiceDiag.snippet(input.joinToString(" ") { it.text })}")
        }; val token = generation; val source = state.source; val contextGeneration = agentContextGeneration
        val payload = modePolicy.input(source, input, repository.people, previous, previousReply).put("recordId", record?.id).put("recordRevision", record?.revision).put("processingComplete", true)
        val voice = VoiceRequest(input.joinToString(" ") { it.text }, modePolicy.agentPrompt + "\n" + payload, source, input.lastOrNull()?.roundId,
            true, record?.id, record?.revision ?: 1, input.any { it.processingMode == "backfill" })
        dispatching = true; val ids = input.map { it.id }.toSet(); pendingAgent.removeAll { it.id in ids }
        VoiceDiag.log("STEP_DRAIN dispatch text=${VoiceDiag.snippet(voice.text)} tokenOk=${token == generation} src=${source} dispatching=true")
        main.post {
            var accepted: Boolean? = null
            try { accepted = if (token == generation && contextGeneration == agentContextGeneration) request(voice) else null }
            catch (error: Exception) { VoiceDiag.log("STEP_DRAIN request THREW ${error.javaClass.simpleName}:${error.message}") }
            VoiceDiag.log("STEP_DRAIN request returned=$accepted")
            worker.post {
                if (token != generation || contextGeneration != agentContextGeneration) return@post
                dispatching = false
                if (accepted == true) {
                    // 记下这一轮已经交付：NATIVE 后续音频帧不再重开 ASR（见 process()）。
                    if (source == ConversationSource.NATIVE) deliveredRound = roundId
                    previous = input.map { it.text }; publish(state.copy(status = "已按来源声道交付本机Agent")); drainAgent()
                }
                else if (accepted == false) { pendingAgent.addAll(0, input); worker.postDelayed({ drainAgent() }, 1_000) }
            }
        }
    }
    /** 识别碎片判定：按片段拆开逐个看，全部是碎片才当噪声。 */
    private fun isNoiseUtterance(text: String): Boolean = noiseFragments(text).all { isNoiseFragment(it) }

    /**
     * 单个片段是不是识别幻觉。
     * 真机上 ASR 会把连续语音和一串幻觉拼成一条长文本（"…天气。Yeah. Yeah. 嗯。Yeah."），
     * 所以判定必须落到片段粒度，不能只看整段——整段有实词就放行会把幻觉全带进模型。
     */
    private fun isNoiseFragment(fragment: String): Boolean {
        val lower = fragment.trim().trim('.', '。', ',', '，', '!', '！', '?', '？', ';', '；', ':', '：', '、', ' ').lowercase()
        if (lower.isEmpty()) return true
        if (lower in NOISE_WORDS) return true
        // 单独成句的语气词：真实回答不会只有一个"嗯"
        if (lower.length == 1 && lower[0] in "嗯哦啊呃唉额噢欸") return true
        return lower.length <= 3 && lower.all { it.code < 128 }
    }

    /**
     * 逐句剔除幻觉，保留实词。
     * 不用"整段丢弃"是因为幻觉总是混在真话后面，整段丢会把用户真正说的问题一起丢掉。
     */
    private fun stripNoise(text: String): String =
        text.split(Regex("(?<=[。！？.!?])\\s*"))
            .filter { it.isNotBlank() && !isNoiseFragment(it) }
            .joinToString("")
            .trim()

    /**
     * 拆片段：`"The. Yeah."` → `[The, Yeah]`。
     * 之前按整串判断，两三个碎片拼起来就超出了词表和长度阈值，于是 `The. Yeah.` 一路派发到模型，
     * 换来一段"嗯，我在呢"的回答——用户听到的就是杂音。
     */
    private fun noiseFragments(text: String): List<String> =
        text.split(Regex("[\\s,，.。!！?？、;；:：~～…]+")).filter { it.isNotBlank() }

    private val NOISE_WORDS = setOf("yeah", "the", "ok", "okay", "um", "uh", "hmm", "ah", "oh", "hm", "thank", "thanks")

    /** 记一笔"刚向眼镜发过回答"，供回声抑制使用。answerLength 用来估算播完时间。 */
    fun noteReplySent(answerLength: Int) {
        val now = System.currentTimeMillis()
        lastReplySentAt = now
        // 中文播报约 4.5 字/秒，留 220ms/字；上限 30s，避免超长回答把麦锁太久。
        lastReplyUntil = now + (answerLength.coerceAtLeast(1) * 220L).coerceAtMost(30_000L)
    }

    /** 回答是否还在播。播报期间任何识别结果都不该进模型、也不该推屏。 */
    fun isAnswering(): Boolean = System.currentTimeMillis() < lastReplyUntil

    /**
     * 回声抑制：回答播出去的这段时间里，识别到的基本都是麦克风收回来的自己的声音
     * （日志里 agent 的话刚发出 0.2s，就冒出 STEP_ASR_FINAL "Yeah."）。
     * 短句一律丢弃；长句说明用户真的在插话，照常放行。
     */
    private fun isEcho(text: String): Boolean {
        if (System.currentTimeMillis() >= lastReplyUntil) return false
        return text.trim().length <= 14 || isNoiseUtterance(text)
    }

    private fun pauseLive(message: String) {
        cancelASR(); liveBackfill = false; deferredProcessing = true; tail?.close(); tail = null
        nextBackfillAt = System.currentTimeMillis() + 60_000; markPending("$message；全部声道原音频保留，稍后分别补齐")
    }
    private fun markPending(message: String) {
        record?.let { if (!it.processingPending) { record = it.copy(processingPending = true); saveRecord() } }
        publish(state.copy(status = message))
    }
    private fun recoveryStart(): Long = lanes().minOf { record!!.completedFrames(it) }.coerceAtMost(samples)
    private fun beginBackfill(live: Boolean) {
        val old = record!!; config = settings.read(); cancelASR(); pendingSentences.clear()
        lanes().forEach { laneStarts[it] = old.completedFrames(it).coerceAtMost(old.audioSamples.takeIf { !old.audioPending } ?: samples); inputThrough[it] = laneStarts.getValue(it) }
        tailSamples = recoveryStart(); roundBaseMS = tailSamples / 16
        prepareChannels(old.audioChannels, recovering = true)
        tail?.close(); tail = recordings.growing(old.audioId ?: old.id, tailSamples)
        liveBackfill = live; deferredProcessing = false
        val token = generation; val epoch = asrEpoch
        val pump = object : Runnable {
            override fun run() {
                if (token != generation || epoch != asrEpoch || closing || !state.running) return
                try {
                    if (activeASR.values.any { !it.canAcceptAudio() }) { worker.postDelayed(this, 100); return }
                    val pcm = tail?.nextBlock()
                    if (pcm != null) { val begin = tailSamples; tailSamples += pcm.frames; if (!live) samples = tailSamples; process(pcm, begin) }
                    else if (!live && tail?.finished == true) { replayReadComplete = true; stop(); return }
                    if (live) {
                        val pending = samples - tailSamples > 16000
                        if (record?.processingPending != pending) { record = record?.copy(processingPending = pending); saveRecord() }
                    }
                    worker.postDelayed(this, if (pcm == null) 100 else if (live) 10 else 100)
                } catch (error: Exception) {
                    if (live) pauseLive(error.message ?: "恢复处理失败") else { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; fail(error.message ?: "补齐失败", token) }
                }
            }
        }; worker.post(pump)
    }
    private fun resumeLive() { try { beginBackfill(true) } catch (error: Exception) { pauseLive(error.message ?: "恢复初始化失败") } }
    fun resetAgentConversation() {
        agentContextGeneration++
        worker.post { previous = emptyList(); previousReply = ""; pendingAgent.clear(); dispatching = false }
    }
    fun rememberReply(question: String, reply: String) {
        val contextGeneration = agentContextGeneration
        worker.post { if (contextGeneration == agentContextGeneration) { previous = listOf(question); previousReply = reply } }
    }
    fun handoffForWake(ready: () -> Unit) { if (!state.running) main.post(ready) else { stopAfter = ready; stop() } }
    private var stopAfter: (() -> Unit)? = null
    fun stop() {
        if (!state.running || closing) return
        closing = true; publish(state.copy(stopping = true, status = "保存全部声道并等待各路转写收尾…"))
        if (!replaying) main.post { capture(state.source, false) }
        writer.post {
            val count = if (savingAudio && captureChannels > 0) recordings.finish() else if (replaying) record!!.audioSamples else samples
            savingAudio = false
            worker.post {
                if (liveBackfill && !deferredProcessing) runCatching {
                    while (activeASR.values.all { it.canAcceptAudio() }) { val pcm = tail?.nextBlock() ?: break; val begin = tailSamples; tailSamples += pcm.frames; process(pcm, begin) }
                }.onFailure { pauseLive(it.message ?: "收尾等待补齐") }
                val pending = if (liveBackfill) deferredProcessing || tailSamples < count else deferredProcessing || record?.processingPending == true
                record = record?.copy(audioSamples = count, audioPending = false, endedAt = record?.endedAt ?: System.currentTimeMillis(), processingPending = pending)
                tail?.close(); tail = null; liveBackfill = false
                engines.values.forEach { it.flush() }; drainSentences(); finishRounds(); learnSelf()
                if (rounds.isEmpty()) completeStop() else {
                    val token = generation
                    drainTimeout = Runnable { if (token == generation && closing) { cancelASR(); replayFailed = replaying; deferredProcessing = true; record = record?.copy(processingPending = true); completeStop("未完成的声道稍后从原音频补齐") } }
                        .also { worker.postDelayed(it, 30_000) }
                }
            }
        }
    }
    private fun completeStop(message: String = "全部原音频和各路已完成发言已保存") {
        drainTimeout?.let(worker::removeCallbacks); drainTimeout = null
        tail?.close(); tail = null; engines.values.forEach { it.flush() }; drainSentences()
        learnSelf(); learner?.close(); learner = null; learnedWindows.clear()
        if (replaying && replayReadComplete && !replayFailed && !deferredProcessing) record = record?.copy(processingPending = false)
        else if (replaying) { record = record?.copy(processingPending = true); nextBackfillAt = System.currentTimeMillis() + 60_000 }
        if (pendingSentences.isNotEmpty()) record = record?.copy(processingPending = true)
        saveRecord(); val finished = record
        if (pendingAgent.isNotEmpty()) {
            val input = pendingAgent.toList(); val source = state.source
            val payload = modePolicy.input(source, input, repository.people, previous, previousReply).put("recordId", finished?.id).put("recordRevision", finished?.revision)
            val voice = VoiceRequest(input.joinToString(" ") { it.text }, modePolicy.agentPrompt + "\n" + payload, source, input.lastOrNull()?.roundId,
                true, finished?.id, finished?.revision ?: 1, input.any { it.processingMode == "backfill" })
            val contextGeneration = agentContextGeneration
            main.post { if (contextGeneration == agentContextGeneration) request(voice) }
        }
        replaying = false; pendingSentences.clear(); pendingAgent.clear(); dispatching = false; engines.values.forEach { it.reset() }; manualSpeakers.clear(); closing = false
        publish(state.copy(running = false, stopping = false, segments = finished?.segments.orEmpty(), activeRecord = null, records = repository.records, status = message))
        if (finished != null && finished.mode != ConversationMode.ENROLL && !finished.processingPending && finished.segments.isNotEmpty()) { enqueueSummary(finished.id, "record_end"); scheduleDaySummaries(finished.source == ConversationSource.ALWAYS_ON) }
        val continuation = stopAfter; stopAfter = null; main.post { if (continuation != null) continuation() else stopped() }
    }
    fun saveEnrollment(name: String, self: Boolean, contactUri: String? = null, confirmAllSamples: Boolean = false) { worker.post {
        check(state.running && state.mode == ConversationMode.ENROLL && !closing)
        engine(enrollmentChannel).flush(); val assessment = engine(enrollmentChannel).enrollment()
        check(assessment.ready || confirmAllSamples && assessment.confirmationVectors.isNotEmpty()) { assessment.message }
        var stored = enrollmentTarget?.let { target -> repository.people.firstOrNull { it.id == target.id } ?: target }
        // The target may have been merged while recording; save onto the profile that is still active.
        while (stored?.mergedInto != null) stored = repository.people.firstOrNull { it.id == stored!!.mergedInto } ?: break
        // A profile reached through a merge keeps its own current name and contact; only the voice fields change.
        val merged = stored != null && enrollmentTarget != null && stored.id != enrollmentTarget!!.id
        val person = (stored ?: VoicePerson(name = name, self = self, contactUri = contactUri)).copy(name = if (merged) stored!!.name else name, self = self,
            contactUri = if (merged) stored!!.contactUri else contactUri, samples = if (assessment.ready) assessment.vectors else assessment.confirmationVectors, unnamed = false, autoPending = emptyList())
        repository.savePerson(person); publish(state.copy(people = repository.people, status = "${person.name}的声音已保存在本机")); stop()
    } }
    fun bind(recordId: String, speakerLabel: String, person: VoicePerson, rememberVoice: Boolean) { worker.post {
        val old = record?.takeIf { it.id == recordId } ?: repository.records.first { it.id == recordId }
        repository.bindSpeakerVoice(old, speakerLabel, person, rememberVoice)
        val revised = old.copy(speakerPeople = old.speakerPeople + (speakerLabel to person.id))
        repository.save(revised)
        if (record?.id == recordId) { record = revised; manualSpeakers[speakerLabel] = person.id }
        applyCorrection(mapOf(recordId to old.segments.filter { it.speaker == speakerLabel }.map { it.id }.toSet()), person.id)
    } }
    fun correctSpeaker(recordId: String, ids: Set<String>, personId: String?, person: VoicePerson? = null) { worker.post {
        // Only a newly created person is stored here; an existing row from UI state may be stale (e.g. auto samples learned since).
        person?.takeIf { p -> repository.people.none { it.id == p.id } }?.let(repository::savePerson); applyCorrection(mapOf(recordId to ids), personId)
    } }
    fun correctSpeakers(selection: Map<String, Set<String>>, personId: String?) { worker.post { applyCorrection(selection, personId) } }
    private fun applyCorrection(selection: Map<String, Set<String>>, personId: String?) {
        selection.forEach { (id, ids) -> repository.correctSpeaker(id, ids, personId) }
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people, segments = record?.segments ?: state.segments, activeRecord = if (state.running) record else null))
    }
    fun renamePerson(id: String, name: String) { worker.post {
        repository.savePerson(repository.people.first { it.id == id }.copy(name = name, unnamed = false))
        publish(state.copy(people = repository.people))
    } }
    fun mergePeople(sourceIds: Set<String>, targetId: String, recordIds: Set<String>) { worker.post {
        discardLearning()
        repository.mergePeople(sourceIds, targetId, recordIds)
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people))
    } }
    fun splitPerson(personId: String, newName: String, selection: Map<String, Set<String>>) { worker.post {
        val person = repository.people.first { it.id == personId }
        // A split must learn only the selected historical voice samples.
        val vectors = selection.flatMap { (id, ids) ->
            val row = repository.records.first { it.id == id }
            if (row.audioPending || row.audioSamples == 0L) emptyList() else row.segments.filter { it.id in ids && it.personId == personId && !it.mixed && it.endMS - it.beginMS >= 800 }
                .mapNotNull { segment ->
                    val pcm = recordings.readSamples(row.audioId ?: row.id, segment.beginMS, minOf(segment.endMS, segment.beginMS + 3000), segment.sourceChannel)
                    engine(segment.sourceChannel).embedding(pcm)
                }
        }
        val created = VoicePerson(name = newName, model = person.model, samples = vectors.takeLast(20))
        repository.savePerson(created); applyCorrection(selection, created.id)
    } }
    fun correctMemory(recordId: String, memoryId: String, subject: String, text: String) { worker.post {
        repository.correctMemory(recordId, memoryId, subject, text); publish(state.copy(records = repository.records))
    } }
    fun removeVoice(id: String) { worker.post { discardLearning(); repository.removeVoice(id); publish(state.copy(people = repository.people)) } }
    fun clearAutoSamples(id: String) { worker.post { discardLearning(); repository.clearAutoSamples(id); publish(state.copy(people = repository.people)) } }
    private fun day(time: Long) = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()
    private fun summaryConfigured() = settings.read().let { MobileModelEndpoint.isConfigured(it.optString("modelUrl"), it.optString("modelName"), it.optString("modelKey")) }
    /**
     * 自动摘要开关。原先没有这个开关：只要配了模型，每段录音结束、每 15 秒滚动、每天结束
     * 都会把完整转写和人物名单发给模型，用户没有任何办法只保留手动整理。
     */
    private fun autoSummaryEnabled() = runCatching { settings.read().optBoolean("autoSummary", true) }.getOrDefault(true)
    fun summarize(recordId: String) { worker.post { enqueueSummary(recordId, "manual", manual = true) } }
    private fun scheduleDaySummaries(includeToday: Boolean) {
        if (!summaryConfigured()) return
        val today = LocalDate.now().toString()
        val days = repository.records.filter { it.source == ConversationSource.ALWAYS_ON && !it.processingPending }
            .flatMap { row -> row.segments.map { day(row.timeOf(it)) } }.distinct().filter { includeToday || it < today }
        days.forEach { date ->
            val sources = repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && row.segments.any { day(row.timeOf(it)) == date } }
            if (sources.any { it.processingPending }) return@forEach
            if (repository.records.any { row -> row.summaries.any { it.kind == "day_end" && it.day == date && !it.stale } }) return@forEach
            sources.maxByOrNull { it.createdAt }?.let { enqueueSummary(it.id, "day_end", date) }
        }
    }
    private fun enqueueSummary(id: String, kind: String, date: String = "", manual: Boolean = false) {
        if ((!manual && !autoSummaryEnabled()) || !summaryConfigured() || activeSummary == Triple(id, kind, date) || summaryJobs.any { it.first == id && it.second == kind && it.third == date }) return
        summaryJobs += Triple(id, kind, date); drainSummaries()
    }
    private fun drainSummaries() {
        if (state.summarizing || summaryJobs.isEmpty()) return
        val (id, kind, date) = summaryJobs.removeFirst()
        val target = repository.records.firstOrNull { it.id == id } ?: return drainSummaries()
        val sources = if (kind == "day_end") repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && row.segments.any { day(row.timeOf(it)) == date } } else listOf(target)
        val input = if (kind == "day_end") target.copy(segments = sources.flatMap { row -> row.segments.filter { day(row.timeOf(it)) == date } }) else target
        if (input.segments.isEmpty()) return drainSummaries()
        val versions = sources.associate { it.id to it.segments.map { segment -> segment.json().toString() } }
        val cfg = settings.read(); activeSummary = Triple(id, kind, date); publish(state.copy(summarizing = true))
        inference.execute {
            val result = runCatching { summarizer.summarize(input, repository.people, cfg) }
            worker.post {
                result.fold({ summarized ->
                    val currentSources = if (kind == "day_end") repository.records.filter { row -> row.source == ConversationSource.ALWAYS_ON && row.segments.any { day(row.timeOf(it)) == date } }
                        else repository.records.filter { it.id == id }
                    val valid = currentSources.map { it.id }.toSet() == versions.keys && versions.all { (recordId, segments) ->
                        repository.records.firstOrNull { it.id == recordId }?.segments?.map { it.json().toString() } == segments }
                    if (valid) repository.records.firstOrNull { it.id == id }?.let { current ->
                        val snapshot = RecordSummary(kind, summarized.summary, recordIds = sources.map { it.id }, day = date)
                        val snapshots = current.summaries.filterNot { kind == "day_end" && it.kind == kind && it.day == date } + snapshot
                        val updated = if (kind == "day_end") current.copy(summaries = snapshots) else current.copy(summary = summarized.summary,
                            memories = summarized.memories, summaryStale = false, summaries = snapshots)
                        val saved = repository.save(updated)
                        if (record?.id == id) record = saved
                    }
                }, { error -> publish(state.copy(error = "摘要稍后可重试：${error.message}")) })
                activeSummary = null; publish(state.copy(summarizing = false, records = repository.records, activeRecord = if (state.running) record else null)); drainSummaries()
            }
        }
    }
    fun refreshRecords() { worker.post {
        record?.let { active -> record = repository.records.firstOrNull { it.id == active.id } ?: active }
        publish(state.copy(records = repository.records, people = repository.people, activeRecord = if (state.running) record else null))
    } }
    fun configurationChanged() { worker.post { nextBackfillAt = 0; if (!state.running) resumePending() } }
    private fun resumePending() {
        if (state.running || closing || resourceConstraint() != null || System.currentTimeMillis() < nextBackfillAt || settings.read().optString("asrKey").isBlank()) return
        repository.records.filter { it.processingPending && !it.audioPending && it.audioSamples > 0 }.minByOrNull { it.createdAt }?.let { retranscribe(it.id) }
    }
    fun retranscribe(recordId: String) {
        check(!state.running && !closing && state.modelReady) { "请先停止当前记录" }
        val old = repository.records.first { it.id == recordId }; require(old.audioSamples > 0)
        val cfg = settings.read(); require(cfg.optString("asrKey").isNotBlank()) { "请先填写ASR密钥" }
        ++generation
        publish(state.copy(running = true, stopping = false, mode = old.mode, source = old.source, status = "按各路已完成游标分别补齐，原文与人工更正保留",
            error = null, activeRecord = old, segments = old.segments, decodedSeconds = 0.0))
        worker.post {
            config = cfg; samples = old.audioSamples; roundId = null; replaying = true; replayFailed = false; replayReadComplete = false; deferredProcessing = false; savingAudio = false
            pendingSentences.clear(); pendingAgent.clear(); manualSpeakers.clear(); inputThrough.clear(); record = repository.save(old.copy(processingPending = true))
            try { beginBackfill(false) }
            catch (error: Exception) { replayFailed = true; deferredProcessing = true; nextBackfillAt = System.currentTimeMillis() + 60_000; fail(error.message ?: "补齐初始化失败", generation) }
        }
    }
    private fun fail(message: String, token: Int) {
        if (token != generation || !state.running) return
        publish(state.copy(error = message)); stop()
    }
    private fun publish(next: ConversationState) { state = next; main.post(changed) }
    fun close() {
        worker.removeCallbacks(maintenance)
        if (state.running && !closing) stop()
        writer.post { worker.post {
            generation++; cancelASR(); tail?.close(); engines.values.forEach { it.close() }; engines.clear(); learner?.close(); learner = null; summarizer.close(); inference.shutdownNow()
            writerThread.quitSafely(); thread.quitSafely()
        } }
    }
}
