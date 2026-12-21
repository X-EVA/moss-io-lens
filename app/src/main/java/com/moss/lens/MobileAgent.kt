// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

/** The companion exposes tools and facts; the agent (local in-process or DSH Go) owns response semantics. */
internal class MobileAgent(private val settings: AppSettings, private val repository: ConversationRepository,
    private val restored: (String, String, JSONObject) -> Unit, private val changed: () -> Unit,
    private val tool: (String, JSONObject, () -> Boolean, (Result<JSONObject>) -> Unit) -> Unit,
    private val historyFile: File,
    private val state: () -> JSONObject = { JSONObject() },
    private val notes: () -> String = { "" },
    private val finalAnswer: (String, String) -> Unit,
    private val streaming: (String) -> Unit = {}) {
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var requestId: String? = null
    var running = false; private set
    var status = "选择本地 Agent 或 DSH Go 后即可使用"; private set
    var answer = ""; private set
    var question = ""; private set
    var ephemeral = false; private set
    val harness = DshRelay(main, repository, restored) { message -> if (running) { status = message; changed() } }

    /** Local in-process agent (形态 A). Lazily created; shares the same tool executor. */
    private val localBrain by lazy {
        LocalBrain(settings, { name, args, cb ->
            tool(name, args, { true }, cb)   // P0 tools are already gated by LocalBrain's whitelist
        }, changed, historyFile, state, notes)
    }

    // Elapsed-seconds ticker: a turn in flight must always show that it is alive.
    private var turnStartedAt = 0L
    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            status = "本地 Agent 处理中… ${(System.currentTimeMillis() - turnStartedAt) / 1000}s"
            changed()
            main.postDelayed(this, 1000)
        }
    }
    private fun startTicker() {
        turnStartedAt = System.currentTimeMillis()
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1000)
    }
    private fun stopTicker() { main.removeCallbacks(ticker) }

    /** Backend selector: "local" (in-process agent) vs anything else = DSH Go (default for legacy). */
    private fun backend(): String = settings.read().optString("mobileAgentBackend", "dsh").trim().lowercase()

    fun submit(text: String, context: String = "", allowTools: Boolean = true, retainHistory: Boolean = true, forceDsh: Boolean = true) {
        check(!running) { "请等待回答，或先停止" }
        val session = ++generation
        question = text; answer = ""; running = true; ephemeral = !retainHistory

        // Local agent path — no DSH Go dependency.
        if (!forceDsh && backend() == "local") {
            status = "本地 Agent 处理中…"; changed(); startTicker()
            val accepted = localBrain.submit(text, context, isVoice = false, onDelta = { partial ->
                // Streaming: the bubble fills while the model is still writing.
                if (session == generation) {
                    main.post {
                        if (session == generation && running) {
                            answer = partial
                            status = "生成中… ${(System.currentTimeMillis() - turnStartedAt) / 1000}s"
                            changed()
                            runCatching { streaming(partial) }
                        }
                    }
                }
            }) { reply ->
                if (session == generation) {
                    stopTicker()
                    requestId = null; running = false
                    if (reply.status == "OK") {
                        answer = reply.answer
                        status = "本地 Agent 已回答（${reply.provider.substringAfterLast('/')} · ${reply.totalMs}ms）"
                        changed(); finalAnswer(text, reply.answer)
                    } else {
                        val reason = when (reply.status) {
                            "NO_TEXT_2X" -> "模型连续两轮没有正文，请重试"
                            "TIMEOUT" -> "回答超时（${reply.totalMs / 1000}s），请重试"
                            "UNREACHABLE" -> "模型服务不可达，请检查地址与 Key"
                            "NO_KEY" -> "请先填写模型 API Key"
                            "CANCELLED" -> "已取消"
                            else -> "本地 Agent 错误：${reply.errorCode.ifBlank { reply.status }}"
                        }
                        status = reason
                        // P0: a failed turn must be VISIBLE in the transcript, never a silent gap.
                        if (reply.status != "CANCELLED") {
                            answer = "⚠️ $reason（${reply.totalMs / 1000}s · ${reply.errorCode.ifBlank { reply.status }}）"
                        }
                        changed()
                    }
                } else {
                    // Stale session: the flag belongs to the newer turn; do nothing but release UI.
                    changed()
                }
            }
            if (!accepted) {
                stopTicker(); running = false
                status = "上一轮还在处理，请稍等或点停止"
                answer = "⚠️ 上一轮还在处理，本次未发送"
                changed()
            }
            return
        }

        // DSH Go path (existing behaviour).
        status = "等待本机外部Agent接收…"; changed()
        requestId = harness.submit(text, context) { result ->
            if (session == generation) {
                requestId = null; running = false
                result.fold({ reply -> answer = reply; status = "本机Agent本轮已结束"; changed(); finalAnswer(text, reply) },
                    { error -> status = error.message ?: "本机Agent任务未完成"; changed() })
            }
        }
    }

    /** Voice path: run a turn through the local agent without touching harness/generation.
     *  Callback is delivered on the main thread. */
    fun answerLocally(text: String, context: String, onDelta: (String) -> Unit = {}, done: (LocalBrain.Reply) -> Unit) {
        val accepted = localBrain.submit(text, context, isVoice = true, onDelta = onDelta, done = done)
        if (!accepted) {
            // submit() refuses while another turn is running. Dropping the return value here
            // meant the voice question vanished with nothing said to the wearer.
            VoiceDiag.log("BRAIN voice rejected: 上一轮还在处理")
            main.post { done(LocalBrain.Reply("", "BUSY", "上一轮还在处理，本次未发送", "", 0, 0, 0)) }
        }
    }

    fun localAvailable(): Boolean =
        backend() == "local" && settings.read().optString("modelKey").isNotBlank()

    fun cancel() {
        generation++
        stopTicker()
        localBrain.cancel()
        requestId?.let(harness::cancelRequest); requestId = null
        running = false; status = "已停止；已执行的操作会保留"; changed()
    }
    fun clear() { cancel(); question = ""; answer = ""; changed() }
    fun newConversation() { cancel(); localBrain.clearHistory(); question = ""; answer = ""; changed() }

    /** Cheap gateway warm-up; call when the assistant screen opens, not when a turn starts. */
    fun warmBrain() { runCatching { localBrain.warm() } }
    val servingModel: String get() = runCatching { localBrain.servingModel }.getOrDefault("")
    fun close() { generation++; stopTicker(); running = false; localBrain.close() }
}