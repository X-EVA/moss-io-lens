// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONObject
import java.util.UUID

/** Native assistant and LifeLog wire ownership. No account login or official cloud relay. */
internal class GlassesVoiceTransport(
    private val write: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val wake: () -> Unit, private val beginRound: () -> Unit,
    private val endRound: (Boolean) -> Unit, private val audio: (ByteArray) -> Unit,
    private val failure: (String) -> Unit,
) {
    var source: ConversationSource? = null; private set
    var wakeId: String? = null; private set
    var nativeActive = false; private set
    private var nativeCode = 0
    private var loggedAudio = false
    private var partialSent = ""
    private var streamSent = ""
    private var streamAt = 0L
    /** 这轮回答预计播完的时刻；在此之前收到的识别结果不推屏，避免顶掉正在播的回答。 */
    @Volatile private var answerUntil = 0L
    private var sequence = 0x7100
    private var lifeTask: String? = null
    private var lastReply: String? = null
    private var advancedReply: String? = null
    /** 这一轮已经发过 final=true 的整句；在它之前缓存的 partial 不能再回吐。 */
    private var finalizedWake: String? = null
    private val client = UUID.randomUUID().toString().replace("-", "")
    fun start(next: ConversationSource) {
        check(source == null || source == next) { "请先结束原音频功能" }
        source = next
        finalizedWake = null
        when (next) {
            ConversationSource.NATIVE -> {
                check(nativeActive && nativeCode in 1..6) {
                    L("请先说“小雷小雷”唤醒眼镜，并启用自动接听", "Say \"Hey RayNeo\" to wake the glasses and enable auto-answer first")
                }
                send(0x0d, 2, JSONObject().put("rc", 1)); send(0x0d, 9, JSONObject().put("rc", 1))
            }
            ConversationSource.ALWAYS_ON -> send(0x0f, 20, JSONObject().put("cmd", "life_log_switch")
                .put("payload", JSONObject().put("value", 1).put("mode", 0).put("data", "{\"delay\":2}")))
            ConversationSource.REALTIME -> Unit
        }
    }
    fun stop() {
        val previous = source; source = null; lifeTask = null; finalizedWake = null
        if (previous == ConversationSource.NATIVE) send(0x0d, 2, JSONObject().put("rc", 2))
        if (previous == ConversationSource.ALWAYS_ON) send(0x0f, 20, JSONObject().put("cmd", "life_log_switch")
            .put("payload", JSONObject().put("value", 0).put("mode", 0).put("data", "")))
    }
    fun disconnected() { source = null; nativeActive = false; wakeId = null; lifeTask = null; partialSent = ""; streamSent = ""; finalizedWake = null }
    fun receive(frame: ProtocolCodec.Frame) {
        if (frame.protocol == 0x0f) {
            val message = ProtocolCodec.message(frame.payload); val body = message.json?.let(::JSONObject) ?: return
            if (message.type == 21 && source == ConversationSource.ALWAYS_ON && body.optString("cmd") == "life_log_switch_result") {
                val code = body.optJSONObject("payload")?.optInt("value", -1) ?: -1
                if (code != 0) failure("眼镜拒绝全天智记：" + when (code) { 1 -> "麦克风权限关闭"; 2 -> "眼镜折叠"; 3 -> "电量过低"; else -> "设备码$code" })
            }
            return
        }
        if (frame.protocol != 0x0d) return
        val message = ProtocolCodec.message(frame.payload)
        val body = message.json?.let(::JSONObject) ?: JSONObject()
        if (message.type != 3) android.util.Log.i("Moss", "语音帧 p=0d t=${message.type} audio=${message.audio?.size ?: 0} json=${message.json?.take(160)}")
        when (message.type) {
            1 -> {
                nativeActive = true; nativeCode = body.optInt("rc"); wakeId = UUID.randomUUID().toString()
                lastReply = null; advancedReply = null; loggedAudio = false; partialSent = ""; finalizedWake = null
                streamSent = ""; streamAt = 0L
                android.util.Log.i("Moss", "唤醒事件 rc=$nativeCode source=$source")
                VoiceDiag.log("STEP_WAKE t=1 rc=$nativeCode wakeId=$wakeId source=$source nativeActive=true")
                if (nativeCode in 1..6) wake()
            }
            3 -> if (source == ConversationSource.NATIVE) message.audio?.let {
                if (!loggedAudio) { loggedAudio = true; android.util.Log.i("Moss", "麦克风音频首帧 bytes=${it.size}") }
                audio(it)
            }
            8 -> {
                VoiceDiag.log("STEP_ABORT t=8 rc=${body.optInt("rc")} text=${body.optString("text")} nativeActive true->false wake=$wakeId")
                nativeActive = false; partialSent = ""; streamSent = ""; finalizedWake = null
                if (source == ConversationSource.NATIVE) endRound(true)
            }
            11 -> if (nativeActive && lastReply != null && advancedReply != lastReply) {
                val sid = body.optString("sid")
                if (sid.isNotBlank() && sid != lastReply) return
                advancedReply = lastReply; finalizedWake = null; wakeId = UUID.randomUUID().toString(); wake()
            }
            161 -> if (source == ConversationSource.ALWAYS_ON && lifeTask == null) {
                val id = UUID.randomUUID().toString().lowercase(); lifeTask = id; finalizedWake = null
                beginRound()
                send(0x0d, 162, JSONObject().put("taskId", id).put("idleTimeoutSec", 300))
                send(0x0d, 168, JSONObject().put("inRealtimePage", false))
            }
            163 -> if (source == ConversationSource.ALWAYS_ON && lifeTask != null) {
                val task = body.optString("taskId")
                if (task.isNotBlank() && task != lifeTask) return
                val bytes = message.audio ?: return
                val count = body.optInt("frameCount", bytes.size / 240)
                if (count !in 1..31 || bytes.size != count * 240) { failure("全天智记音频帧长度异常，已停止本轮"); return }
                repeat(count) { index -> audio(bytes.copyOfRange(index * 240, (index + 1) * 240)) }
            }
            165 -> if (source == ConversationSource.ALWAYS_ON && (body.optString("taskId").isBlank() || body.optString("taskId") == lifeTask)) {
                lifeTask = null; finalizedWake = null; endRound(false)
            }
        }
    }
    fun asr(text: String, expectedWake: String) {
        // 回答还在播的时候，收到的"识别结果"多半是麦克风把喇叭声收回来了。
        // 这时候推 t5 会让眼镜切到"新一轮识别"，把正在播的回答直接顶掉——用户感知为"回答被打断"。
        if (System.currentTimeMillis() < answerUntil) {
            VoiceDiag.log("STEP_ASR_SUPPRESS reason=answering text=${VoiceDiag.snippet(text)}")
            return
        }
        VoiceDiag.log("STEP_ASR_FINAL text=${VoiceDiag.snippet(text)} nativeActive=$nativeActive wakeMatch=${wakeId == expectedWake}")
        if (text.isBlank() || !nativeActive || wakeId != expectedWake) return
        // 整句已定稿：partialSent 归零是为了让下一句从头发增量，但这样一来旧 partial 也能
        // 重新通过单调性检查，把已经定稿的句子覆盖成半句（日志里 FINAL 之后又冒出
        // "那你开声" 就是这条路）。用 finalizedWake 把这轮封住，等新唤醒再解开。
        finalizedWake = expectedWake
        send(0x0d, 4, JSONObject().put("rc", 1))
        send(0x0d, 5, JSONObject().put("text", text).put("final", true))
        partialSent = ""
        send(0x0d, 4, JSONObject().put("rc", 2)); send(0x0d, 9, JSONObject().put("rc", 3))
    }
    /** Live caption while the user is still talking: send only the monotonic suffix. */
    fun asrPartial(text: String, expectedWake: String) {
        // 固件对 t5 final=false 是“追加”渲染：之前发累积全文会叠成
        // 「改改变改变这改变这个」，所以这里只发相对上一帧新增的后缀。
        // 流式结果偶尔会改写前文；改写帧先不推，等 final=true 用整句覆盖。
        if (!STREAM_TO_LENS) return
        if (text.isBlank() || !nativeActive || wakeId != expectedWake) return
        if (expectedWake == finalizedWake) {
            VoiceDiag.log("STEP_ASR_PARTIAL_DROP reason=finalized text=${VoiceDiag.snippet(text)}")
            return
        }
        val clean = text.trim()
        if (clean.length <= partialSent.length || !clean.startsWith(partialSent)) return
        val delta = clean.substring(partialSent.length)
        if (delta.isEmpty()) return
        partialSent = clean
        VoiceDiag.log("STEP_ASR_PARTIAL delta=${VoiceDiag.snippet(delta)} fullLen=${clean.length} -> send 0d/t5 final=false")
        send(0x0d, 5, JSONObject().put("text", delta).put("final", false))
    }
    /**
     * Streaming answer preview: same 0x0D/t32 envelope as [reply] but isFinal=false.
     * 固件对 isFinal=false 同样是追加，所以只发增量；最终 reply() 再发整段 isFinal=true。
     */
    fun replyPartial(text: String, query: String, expectedWake: String) {
        if (!STREAM_TO_LENS) return
        if (!nativeActive || wakeId != expectedWake) return
        val clean = text.trim()
        if (clean.length <= streamSent.length || !clean.startsWith(streamSent)) return
        val delta = clean.substring(streamSent.length)
        if (delta.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - streamAt < STREAM_INTERVAL_MS) return
        streamAt = now; streamSent = clean
        VoiceDiag.log("STEP_REPLY_PARTIAL deltaLen=${delta.length} fullLen=${clean.length} -> send 0d/t32 isFinal=false")
        send(0x0d, 32, JSONObject().put("sub", "workflow").put("vendor", "OpenRayneo").put("uuid", client)
            .put("sid", expectedWake.replace("-", "").lowercase()).put("round", -1)
            .put("timestamp", System.currentTimeMillis() / 1000)
            .put("query", query).put("domain", "chat").put("intent", "chat").put("offline", false)
            .put("answer", JSONObject().put("text", delta).put("isFinal", false)))
    }

    fun reply(text: String, query: String, expectedWake: String): Boolean {
        streamSent = ""; streamAt = 0L
        if (!nativeActive || wakeId != expectedWake) {
            VoiceDiag.log("STEP_REPLY_SILENT_DROP nativeActive=$nativeActive wakeMatch=${wakeId == expectedWake} expected=$expectedWake current=$wakeId text=${VoiceDiag.snippet(text)}")
            return false
        }
        VoiceDiag.log("STEP_REPLY_SEND text=${VoiceDiag.snippet(text)} wake=$expectedWake")
        // 记下这轮回答预计播完的时刻（约 4.5 字/秒，上限 30s），asr() 在这个窗口内不再推屏。
        answerUntil = System.currentTimeMillis() + (text.length.coerceAtLeast(1) * 220L).coerceAtMost(30_000L)
        send(0x0d, 2, JSONObject().put("rc", 2))
        val body = JSONObject().put("sub", "workflow").put("vendor", "OpenRayneo").put("uuid", client)
            .put("sid", expectedWake.replace("-", "").lowercase()).put("round", -1).put("timestamp", System.currentTimeMillis() / 1000)
            .put("query", query).put("domain", "chat").put("intent", "chat").put("offline", false)
            .put("answer", JSONObject().put("text", text).put("isFinal", true))
        lastReply = expectedWake.replace("-", "").lowercase()
        send(0x0d, 9, JSONObject().put("rc", 3)); send(0x0d, 32, body); send(0x0d, 12, JSONObject())
        return true
    }
    private fun send(protocol: Int, type: Int, body: JSONObject) {
        try { write(ProtocolCodec.display(protocol, sequence++ and 65535, type, body.toString())) { result ->
            result.onFailure { failure("眼镜语音控制发送失败：${it.message}") }
        } } catch (error: Exception) { failure("眼镜语音控制发送失败：${error.message}") }
    }

    private companion object {
        /** ~7 updates/s: fast enough to read as typing, slow enough to never queue on RFCOMM. */
        const val STREAM_INTERVAL_MS = 140L
        /** 镜片屏流式预览：只发新增后缀，避免固件 final=false 追加语义造成叠字。 */
        const val STREAM_TO_LENS = true
    }
}
