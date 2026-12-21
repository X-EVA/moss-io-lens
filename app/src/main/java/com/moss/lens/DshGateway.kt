// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Headless handoff to the DSH engine running on the same phone, over its loopback
 * API gateway (`/api-gw/v1`). A spoken sentence becomes one `session.prompt`, and the
 * final assistant text is read back from `session.history` once the turn ends.
 * No screen automation, so DSH may stay in the background while the glasses are worn.
 */
internal object DshGateway {
    /** Set once by the bridge service so key files resolve inside the app sandbox. */
    @Volatile var context: android.content.Context? = null
    private const val DEFAULT_BASE = "http://127.0.0.1:3080/api-gw/v1"
    private const val KEY_FILE = "/sdcard/Download/DSH-Go/api-gw-key.txt"
    private const val KEY_NAME = "dsh-api-key.txt"
    private val media = "application/json".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()

    fun base(config: JSONObject) = config.optString("dshGatewayBase").trim().ifBlank { DEFAULT_BASE }.trimEnd('/')
    fun enabled(config: JSONObject) = config.optString("dshGateway").ifBlank { "true" } != "false"

    /** True when the local gateway answers its unauthenticated health check. */
    fun reachable(config: JSONObject): Boolean {
        val url = base(config) + "/health"
        return try {
            val request = Request.Builder().url(url).get().build()
            http.newCall(request).execute().use { response ->
                val ok = response.isSuccessful
                VoiceDiag.log("STEP_GW reachable url=$url http=${response.code} ok=$ok")
                ok
            }
        } catch (error: Exception) {
            VoiceDiag.log("STEP_GW reachable EXCEPTION url=$url err=${error.javaClass.simpleName}:${error.message} cause=${error.cause?.javaClass?.simpleName}:${error.cause?.message}")
            false
        }
    }

    /** Key from settings, else a key file in the app sandbox, else the DSH CLI's own file. */
    fun key(config: JSONObject): String {
        config.optString("dshApiKey").trim().takeIf { it.isNotBlank() }?.let { return it }
        val ctx = context
        if (ctx != null) {
            val files = listOf(File(ctx.filesDir, KEY_NAME), File(ctx.getExternalFilesDir("dsh"), KEY_NAME))
            for (file in files) {
                val text = runCatching { file.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
                if (!text.isNullOrBlank()) return text
            }
        }
        return runCatching {
            File(KEY_FILE).takeIf { it.canRead() }?.readLines()
                ?.firstOrNull { it.startsWith("Key") }?.substringAfter(':')?.trim().orEmpty()
        }.getOrDefault("")
    }

    /**
     * The key lives in the encrypted settings entry and nowhere else. This used to also drop a
     * plaintext copy in filesDir, which made the encryption pointless: anything that could read
     * one sandbox file got the gateway key. Copies left by an older build are removed here.
     */
    fun saveKey(raw: String): Boolean {
        val trimmed = raw.trim()
        val ctx = context ?: return false
        if (trimmed.isBlank()) return false
        return runCatching {
            listOf(File(ctx.filesDir, KEY_NAME), File(ctx.getExternalFilesDir("dsh"), KEY_NAME))
                .filter { it.isFile }
                .forEach { it.delete() }
            true
        }.getOrDefault(false)
    }

    /** Drops any plaintext key file an older build left behind. Called once at service start. */
    fun purgePlaintextKey() {
        val ctx = context ?: return
        runCatching {
            listOf(File(ctx.filesDir, KEY_NAME), File(ctx.getExternalFilesDir("dsh"), KEY_NAME))
                .filter { it.isFile }
                .forEach { it.delete() }
        }
    }

    /**
     * One-line health report for the settings page and the `dsh_status` tool: where the
     * gateway is, whether it answers without auth, whether a key was found, session count.
     */
    fun diagnose(config: JSONObject): String {
        val keyLen = key(config).length
        val url = base(config) + "/health"
        val health = runCatching {
            http.newCall(Request.Builder().url(url).get().build()).execute().use { "HTTP ${it.code}" }
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
        val count = if (keyLen == 0) "未尝试" else runCatching { sessions(config).length().toString() }.getOrElse { "读取失败（${it.message}）" }
        VoiceDiag.log("STEP_GW diagnose base=${base(config)} health=$health keyLen=$keyLen sessions=$count")
        return "网关=${base(config)} 健康=$health 密钥=${if (keyLen > 0) "${keyLen}位" else "缺失"} 会话数=$count"
    }

    private fun call(config: JSONObject, method: String, payload: JSONObject): JSONObject {
        val key = key(config)
        check(key.isNotBlank()) { "没有 DSH API 密钥" }
        val body = JSONObject().put("type", "client-request").put("rpcId", UUID.randomUUID().toString())
            .put("method", method).put("payload", payload).toString().toRequestBody(media)
        val request = Request.Builder().url("${base(config)}/proxy/$method")
            .header("X-API-Key", key).post(body).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.code == 200) { "DSH 网关 HTTP ${response.code}" }
            val result = JSONObject(text).optJSONObject("result") ?: error("DSH 返回格式异常")
            if (!result.optBoolean("ok")) {
                val error = result.optJSONObject("error")
                error("DSH 拒绝：" + (error?.optString("message")?.ifBlank { null } ?: error?.optString("code") ?: "未知原因"))
            }
            return result.optJSONObject("value") ?: JSONObject()
        }
    }

    private fun sessions(config: JSONObject): JSONArray = call(config, "session.list", JSONObject()).optJSONArray("items") ?: JSONArray()

    /** Session to talk into: the configured one, else a fresh one created for glasses voice. */
    fun ensureSession(config: JSONObject): String {
        val items = sessions(config)
        val wanted = config.optString("dshSessionId").trim()
        if (wanted.isNotBlank() && (0 until items.length()).any { items.getJSONObject(it).optString("sessionId") == wanted }) return wanted
        val created = call(config, "session.create", JSONObject()).optString("sessionId")
        check(created.isNotBlank()) { "DSH 无法新建会话" }
        return created
    }

    private fun history(config: JSONObject, session: String): JSONArray =
        call(config, "session.history", JSONObject().put("sessionId", session)).optJSONArray("events") ?: JSONArray()

    /** One visible line of the DSH conversation, used by the in-app live transcript. */
    data class DshLine(val role: String, val text: String, val seq: Long)

    /** Session to show in the in-app transcript when the user has not picked one: newest first. */
    fun latestSession(config: JSONObject): String {
        val items = sessions(config)
        var best = ""
        var bestAt = 0L
        for (index in 0 until items.length()) {
            val item = items.getJSONObject(index)
            if (!item.optBoolean("agentAvailable")) continue
            val at = item.optLong("updatedAt")
            if (at > bestAt) { bestAt = at; best = item.optString("sessionId") }
        }
        return best
    }

    /** Reads the whole visible transcript of one session (user prompts + assistant answers). */
    fun transcript(config: JSONObject, session: String): List<DshLine> {
        val events = history(config, session)
        val lines = ArrayList<DshLine>()
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index).optJSONObject("event") ?: continue
            val type = event.optString("type")
            if (type != "user/message" && type != "assistant/message") continue
            val data = event.optJSONObject("data") ?: continue
            // assistant/message wraps the payload in `message`; user/message keeps it at top level.
            val content = data.optJSONObject("message")?.optJSONArray("content")
                ?: data.optJSONArray("content") ?: continue
            val joined = (0 until content.length()).map { content.getJSONObject(it) }
                .filter { it.optString("type") == "text" }
                .joinToString("") { it.optString("text") }
                .trim()
            if (joined.isBlank()) continue
            lines += DshLine(if (type == "assistant/message") "DSH" else "我", joined, event.optLong("seq"))
        }
        return lines
    }

    private fun lastSeq(events: JSONArray): Long {
        var max = 0L
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index).optJSONObject("event") ?: continue
            max = maxOf(max, event.optLong("seq"))
        }
        return max
    }

    private fun answerAfter(events: JSONArray, baseline: Long): String {
        var text = ""
        var reasoning = ""
        for (index in 0 until events.length()) {
            val event = events.getJSONObject(index).optJSONObject("event") ?: continue
            if (event.optLong("seq") <= baseline) continue
            if (event.optString("type") != "assistant/message") continue
            val content = event.optJSONObject("data")?.optJSONObject("message")?.optJSONArray("content") ?: continue
            val blocks = (0 until content.length()).map { content.getJSONObject(it) }
            val joined = blocks.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }
            if (joined.isNotBlank()) text = joined
            val think = blocks.filter { it.optString("type") == "reasoning" }.joinToString("") { it.optString("text") }
            if (think.isNotBlank()) reasoning = think
        }
        if (text.isNotBlank()) return text.trim()
        // 这一轮只产出了思考块（回答被截断）时，用思考的最后一句顶上，好过让眼镜一直沉默。
        return reasoning.trim().lineSequence().lastOrNull { it.isNotBlank() }?.trim()?.take(160).orEmpty()
    }

    private fun running(config: JSONObject, session: String): Boolean = runCatching {
        val items = sessions(config)
        (0 until items.length()).map { items.getJSONObject(it) }
            .firstOrNull { it.optString("sessionId") == session }?.optBoolean("running") ?: false
    }.getOrDefault(false)

    /** Sends one sentence and blocks until DSH finishes that turn, returning its answer. */
    fun ask(config: JSONObject, text: String, session: String, timeoutMs: Long = 180_000): String {
        val baseline = runCatching { lastSeq(history(config, session)) }.getOrDefault(0L)
        VoiceDiag.log("STEP_GW ask start session=$session baseline=$baseline text=${VoiceDiag.snippet(text)}")
        call(config, "session.prompt", JSONObject().put("sessionId", session)
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("mode", "queue").put("clientTimeZone", "Asia/Shanghai"))
        VoiceDiag.log("STEP_GW prompt accepted session=$session")
        val deadline = System.currentTimeMillis() + timeoutMs
        var seenRunning = false
        var quietRounds = 0
        var lastBusy: Boolean? = null
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(600)
            val busy = running(config, session)
            if (busy != lastBusy) {
                VoiceDiag.log("STEP_GW running=$busy seenRunning=$seenRunning quietRounds=$quietRounds elapsed=${timeoutMs - (deadline - System.currentTimeMillis())}ms")
                lastBusy = busy
            }
            if (busy) { seenRunning = true; quietRounds = 0; continue }
            if (!seenRunning) { if (++quietRounds < 2) continue }
            val events = history(config, session)
            val pending = (0 until events.length()).any { index ->
                val event = events.getJSONObject(index).optJSONObject("event") ?: return@any false
                event.optLong("seq") > baseline && event.optString("type") == "assistant/message" &&
                    event.optJSONObject("data")?.optJSONObject("message")?.optJSONArray("content")?.let { blocks ->
                        (0 until blocks.length()).any { blocks.getJSONObject(it).optString("type") == "text" }
                    } == true
            }
            val answer = answerAfter(events, baseline)
            if (answer.isNotBlank() || (pending && !busy)) {
                if (answer.isNotBlank()) return answer
            }
            if (!busy && answer.isNotBlank()) return answer
            if (!busy && !seenRunning && ++quietRounds > 3) break
        }
        val late = runCatching { answerAfter(history(config, session), baseline) }.getOrDefault("")
        VoiceDiag.log("STEP_GW timeout lateAnswerLen=${late.length} session=$session")
        if (late.isNotBlank()) return late
        error("DSH 本轮没有返回文本")
    }
}