// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONObject
import java.util.UUID

/** Protocol executor. It reports facts; only GlassesCoordinator chooses pages. */
internal class GlassesDisplay(
    private val write: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val report: (String) -> Unit,
    private val signal: (Long, PageSignal) -> Unit,
    private val onAudio: (Long, ByteArray) -> Unit,
    private val externalPage: (String) -> Unit,
) {
    private var session: PageSession? = null
    private var sid: String? = null
    private var generation = 0
    private var audioAccepted = false
    private var accepted = false
    private var settled = false
    private var writing = false
    private var failed = false
    private var navigationFrameSent = false
    private var audioSeq = 1L
    private var sequence = 0x4000
    private var pending: PageContent? = null
    private var lastWritten: PageContent? = null
    private val recentAudioSequences = ArrayDeque<Long>()
    private var audioReported = false
    private var unmatchedAudioReported = false
    private val timeout = Runnable { fail("眼镜未确认启动或布局，请主动重试") }
    private val settle = Runnable { settled = true; flush() }

    fun start(next: PageSession) {
        check(session == null) { "旧显示会话尚未关闭" }
        reset()
        validate(next.mode, next.content)
        session = next
        val id = UUID.randomUUID().toString().replace("-", "")
        sid = id; pending = next.content
        // The mirror is a page we own; ask the glasses to take the screen even if it still
        // believes an earlier session is open (code 4 refusal after a forced app restart).
        val force = next.content.key.startsWith("mirror")
        val body = JSONObject().put("sid", id).put("trigger", 1).put("force", force).put("code", 0)
            .put("settings", JSONObject().put("mode", if (next.mode == PageMode.NAVIGATION) "translation" else "conversation")
                .put("source_language", "zh-CN").put("target_language", "zh-CN")
                .put("save_audio", false).put("direction", "ahead")
                // Both services read this key; without it the page is treated as a short
                // preview and the device ends the session on its own a few seconds in.
                .put("display_timeout_sec", 3600))
        schedule(timeout, 8_000)
        send(protocol(next.mode), 1, body) { if (sid == id && it.isFailure) fail("显示启动发送失败") }
    }

    private fun confirm(active: PageSession, id: String) {
        val body = JSONObject().put("sid", id).put("trigger", 1).put("force", false).put("code", 1)
            .put("settings", JSONObject().put("mode", if (active.mode == PageMode.NAVIGATION) "translation" else "conversation")
                .put("source_language", "zh-CN").put("target_language", "zh-CN")
                .put("save_audio", false).put("direction", "ahead")
                .put("display_timeout_sec", 3600))
        VoiceDiag.log("DISP tx p=${protocol(active.mode)} t=1 confirm sid=$id")
        send(protocol(active.mode), 1, body) { if (sid == id && it.isFailure) fail("显示确认发送失败") }
    }

    fun update(id: Long, content: PageContent) {
        val active = session ?: return
        if (active.id != id || failed) return
        validate(active.mode, content)
        pending = content
        flush()
    }

    fun receive(frame: ProtocolCodec.Frame, source: String) {
        run {
            val live = session != null
            val msg = runCatching { ProtocolCodec.message(frame.payload) }.getOrNull()
            if (live || frame.protocol == 0x14) {
                VoiceDiag.log(
                    "DISP rx p=%02x t=%d live=$live sid=${sid?.take(6)} ".format(frame.protocol, msg?.type ?: -1) +
                        (msg?.json?.take(180) ?: "audio=${msg?.audio?.size ?: 0}")
                )
            }
        }
        if (frame.protocol == 0x14) {
            val message = ProtocolCodec.message(frame.payload)
            val json = message.json?.let(::JSONObject)
            val activity = message.type == 9 && message.audio?.isNotEmpty() == true ||
                (message.type in setOf(2, 3, 5, 8) && !json?.optString("did").isNullOrBlank() && json?.optInt("code", 1) == 1)
            if (activity) externalPage("检测到眼镜提词器活动，已让出显示")
            return
        }
        val active = session ?: return
        val receivingGeneration = generation
        if (frame.protocol != protocol(active.mode) || sid == null || failed) return
        val message = ProtocolCodec.message(frame.payload)
        val json = message.json?.let(::JSONObject) ?: return
        if (json.optString("sid") != sid) {
            if (message.type == 4 && !unmatchedAudioReported) {
                unmatchedAudioReported = true
                report("收到 $source 音频包，但会话不匹配，未送入解码器")
            }
            return
        }
        if (audioAccepted && message.type == 4) {
            message.audio?.takeIf { it.isNotEmpty() }?.let { packet ->
                val number = json.optLong("seq", -1)
                if (number >= 0) {
                    if (number in recentAudioSequences) return
                    recentAudioSequences.addLast(number)
                    if (recentAudioSequences.size > 64) recentAudioSequences.removeFirst()
                }
                if (!audioReported) {
                    audioReported = true
                    report("收到首个眼镜音频包：$source，${packet.size} 字节")
                }
                onAudio(active.id, packet)
            }
            return
        }
        if (message.type == 3) {
            val reason = json.optInt("reason_code", -1)
            reset()
            signal(active.id, PageSignal.Ended("眼镜请求结束或暂停当前页面（原因 $reason），已让出显示"))
            return
        }
        if (accepted) return
        if (!audioAccepted) {
            if (message.type != 2) return
            cancel(timeout)
            if (json.optInt("code") != 1) { fail("眼镜拒绝启动会话：${json.optInt("code")}"); return }
            audioAccepted = true
            signal(active.id, PageSignal.AudioAccepted(if (active.mode == PageMode.NAVIGATION) 1 else 2))
            if (generation != receivingGeneration) return
            if (active.mode == PageMode.NAVIGATION && !active.content.key.startsWith("mirror")) {
                if (generation != receivingGeneration) return
                val id = sid
                val config = JSONObject().put("font_size", 2).put("content_width", 100).put("max_lines", 5)
                    .put("position", "center").put("is_display", true).put("straight_view", "original")
                schedule(timeout, 8_000)
                send(0x13, 7, JSONObject().put("sid", id).put("force", false)
                    .put("scope", "temporary").put("config", config)) {
                    if (sid == id && it.isFailure) fail("导航布局配置发送失败")
                }
                return
            }
        } else {
            if (active.mode != PageMode.NAVIGATION || message.type != 8) return
            cancel(timeout)
            val config = json.optJSONObject("effective_config")
            if (json.optInt("code") != 1 || config?.optInt("font_size") != 2 || config.optInt("content_width") != 100 || config.optInt("max_lines") != 5) {
                fail("眼镜返回的布局不是字体 2／宽度 100／5 行，已停止发送导航网格")
                return
            }
        }
        accepted = true
        // The device treats the first accepted start as a timed preview and closes it on its
        // own after ~5 s (END_REQUEST reason 1). Firmware ignores that exit while a session
        // counts as active, so the mirror page re-sends the same start with code 1 to confirm.
        // Diagnostic: confirm() re-sent start may itself register a preview session, so the
        // mirror page no longer confirms; it only sends start + text and we watch for END.
        signal(active.id, PageSignal.Settling)
        if (generation != receivingGeneration) return
        schedule(settle, 500)
    }

    private fun flush() {
        if (!accepted || !settled || writing || failed) return
        val content = pending ?: return
        val id = sid ?: return
        val active = session ?: return
        pending = null
        if (content == lastWritten) return
        writing = true
        // Upstream prepends a full-width space to force a repaint on the second and later
        // navigation writes. That makes row 0 21 cells wide, which the stricter firmware
        // (1.0.8.13) can reject. Mirror frames change on their own every few hundred ms,
        // so they do not need the trick and keep the strict 20x5 grid.
        val text = (if (active.mode == PageMode.NAVIGATION && navigationFrameSent && !content.key.startsWith("mirror")) "\u3000" else "") + content.text
        val payload = if (active.mode == PageMode.NAVIGATION) NavigationFrame.result(id, text)
            else JSONObject().put("sid", id).put("mode", 4)
                // The conversation page renders streaming (status 0) transcripts; a status 1
                // "final" line sent while the page still sits in its ready state is dropped
                // (firmware: "CA transcript ignore reason=.. status=.."), so a mirror frame
                // that keeps updating must look like an interim transcript.
                .put("status", if (content.key.startsWith("mirror")) 0 else 1)
                .put("content", JSONObject()
                    .put("source_transcript", text).put("target_translation", content.answer.orEmpty()).put("keyword_info", JSONObject.NULL).put("label", 0))
        VoiceDiag.log("DISP tx p=${protocol(active.mode)} t=5 status=${payload.optInt("status")} len=${text.length}")
        send(protocol(active.mode), 5, payload) { result ->
            if (sid != id) return@send
            writing = false
            if (result.isSuccess) {
                lastWritten = content
                if (active.mode == PageMode.NAVIGATION) navigationFrameSent = true
                signal(active.id, PageSignal.Written(content))
                flush()
            } else fail("显示更新失败：${result.exceptionOrNull()?.message}")
        }
    }

    /** Re-sends the last written content unchanged. The subtitle page ends itself after a few
     *  seconds without traffic, so a mirror page needs a light heartbeat to stay on screen. */
    fun repaint(): Boolean {
        if (!accepted || !settled || writing || failed) return false
        val content = lastWritten ?: return false
        lastWritten = null
        pending = content
        flush()
        return true
    }

    /** Keeps a text-only subtitle page alive: the glasses ends the 0x13 session after a few
     *  seconds unless it keeps receiving traffic, and only the audio field seems to reset that
     *  timer. Sends 60 ms of digital silence, which upstream's own ASR path would also carry. */
    fun keepAliveAudio(): Boolean {
        val id = sid ?: return false
        if (!accepted || failed) return false
        val active = session ?: return false
        if (active.mode != PageMode.NAVIGATION) return false
        val json = JSONObject().put("sid", id).put("seq", audioSeq++)
        return try {
            write(ProtocolCodec.display(0x13, sequence++ and 65535, 4, json.toString(), ByteArray(1920))) { }
            true
        } catch (_: Exception) { false }
    }

    /** Best-effort close on shutdown. Without it the glasses keeps the page and later answers
     *  `code 4 busy_running` to every new start (seen after a forced app restart). */
    fun closeNow() {
        val active = session ?: return
        val id = sid ?: return
        try {
            write(ProtocolCodec.display(protocol(active.mode), sequence++ and 65535, 3,
                JSONObject().put("sid", id)
                    .put("reason_code", if (active.mode == PageMode.NAVIGATION) 10 else 2).put("text", "")
                    .toString())) { }
        } catch (_: Exception) { }
        reset()
    }

    fun stop(token: Long) {
        val active = session; val id = sid
        if (active == null || active.id != token || id == null) { signal(token, PageSignal.Closed()); return }
        reset()
        val closingGeneration = generation
        send(protocol(active.mode), 3, JSONObject().put("sid", id)
            .put("reason_code", if (active.mode == PageMode.NAVIGATION) 10 else 2).put("text", "")) { result ->
            if (generation == closingGeneration) signal(token, PageSignal.Closed(result.exceptionOrNull()?.let { "关闭命令发送失败：${it.message}" }))
        }
    }
    private fun fail(message: String) {
        val active = session ?: return
        if (failed) return
        failed = true; cancel(timeout); cancel(settle)
        signal(active.id, PageSignal.Failed(message))
    }
    fun reset() {
        generation++
        cancel(timeout); cancel(settle)
        session = null; sid = null; audioAccepted = false; accepted = false; settled = false; writing = false; failed = false
        navigationFrameSent = false; pending = null; lastWritten = null
        recentAudioSequences.clear(); audioReported = false; unmatchedAudioReported = false
    }
    private fun protocol(mode: PageMode) = if (mode == PageMode.NAVIGATION) 0x13 else 0x17
    private fun validate(mode: PageMode, content: PageContent) {
        if (mode == PageMode.NAVIGATION) require(NavigationFrame.isGrid(content.text)) { "导航画面必须保持 20 列 × 5 行" }
    }
    private fun send(protocol: Int, type: Int, json: JSONObject, completion: (Result<Unit>) -> Unit) {
        try { write(ProtocolCodec.display(protocol, sequence++ and 65535, type, json.toString()), completion) }
        catch (error: Exception) { completion(Result.failure(error)) }
    }
}

internal object NavigationFrame {
    // A maneuver is always a complete frame. Partial ASR results must not share this path.
    fun result(sid: String, text: String) = JSONObject().put("sid", sid).put("mode", 3).put("status", 1)
        .put("content", JSONObject().put("source_transcript", text))
    fun isGrid(text: String): Boolean =
        text.split('\n').let { rows ->
            rows.size == 5 &&
                rows.all { row ->
                    row.length == 20 &&
                        row.none { ch -> ch.isSurrogate() || Character.isISOControl(ch) }
                }
        }

    private fun grid(): Array<CharArray> = Array(5) { CharArray(20) { '　' } }

    private fun toGridCellChar(codePoint: Int): Char? {
        if (
            codePoint == ' '.code ||
                codePoint == '\n'.code ||
                codePoint == '\r'.code ||
                codePoint == '\t'.code ||
                codePoint == 0x00a0 ||
                codePoint == 0x3000
        ) {
            return '　'
        }
        if (
            codePoint > 0xffff ||
                Character.isISOControl(codePoint) ||
                codePoint in 0x200b..0x200f ||
                codePoint in 0xfe00..0xfe0f ||
                codePoint == 0xfeff
        ) {
            return null
        }
        val category = Character.getType(codePoint).toByte()
        if (
            category == Character.NON_SPACING_MARK ||
                category == Character.ENCLOSING_MARK ||
                category == Character.COMBINING_SPACING_MARK ||
                category == Character.FORMAT ||
                category == Character.SURROGATE ||
                category == Character.PRIVATE_USE ||
                category == Character.UNASSIGNED
        ) {
            return null
        }
        return when (codePoint) {
            in '!'.code..'~'.code -> (codePoint + 0xfee0).toChar()
            '·'.code, '•'.code -> '．'
            '—'.code, '–'.code, '―'.code -> '－'
            '“'.code, '”'.code -> '＂'
            '‘'.code, '’'.code -> '＇'
            else -> codePoint.toChar()
        }
    }

    private fun put(rows: Array<CharArray>, text: String, x: Int, y: Int) {
        if (y !in rows.indices || x >= 20) return
        var col = x.coerceAtLeast(0)
        val iterator = text.codePoints().iterator()
        while (iterator.hasNext() && col < 20) {
            val cell = toGridCellChar(iterator.nextInt()) ?: continue
            rows[y][col++] = cell
        }
    }

    private fun text(rows: Array<CharArray>) = rows.joinToString("\n") { String(it) }

    fun status(title: String, detail: String = ""): String = grid().let {
        put(it, title, 2, 1); put(it, detail, 2, 3); text(it)
    }

    /** Mirror frame: rows 0-1 = lyrics (♪ current / › next), rows 2-4 = navigation.
     *  Uses the same cell-safe put() so the result always satisfies isGrid(). */
    fun mirror(cur: String, tr: String, next: String, direction: String, meters: Int, road: String,
               lyricsEnabled: Boolean, navEnabled: Boolean): String {
        val rows = grid()
        if (lyricsEnabled) {
            val line0 = buildList { if (cur.isNotBlank()) add(cur); if (tr.isNotBlank() && tr != cur) add("($tr)") }
                .joinToString(" ").take(20)
            put(rows, "♪ $line0", 0, 0)
            if (next.isNotBlank()) put(rows, "› $next", 0, 1)
        }
        if (navEnabled && direction.isNotBlank()) {
            val arrow = when (direction) {
                "左转", "左前", "左后", "靠左" -> listOf(" ◀    ", "◀◀    ", " ◀    ")
                "右转", "右前", "右后", "靠右" -> listOf("    ▶ ", "    ▶▶", "    ▶ ")
                "环岛", "到达" -> listOf(" ◎◎   ", "◎  ◎  ", " ◎◎   ")
                "掉头" -> listOf(" ↰↰   ", "↰  ↰  ", " ↰↰   ")
                "直行" -> listOf("  ▲   ", " ▲▲▲  ", "  ▲   ")
                else -> listOf("       ", "       ", "       ")
            }
            arrow.forEachIndexed { i, row -> put(rows, row, 1, 2 + i) }
            put(rows, if (meters <= 0) "现在" else "${meters.coerceAtMost(9999)}米", 8, 2)
            put(rows, direction, 8, 3)
            if (road.isNotBlank()) put(rows, "·${road.take(11)}", 8, 4)
        }
        return text(rows)
    }

    fun render(direction: String, meters: Int, roadLabel: String = ""): String {
        val left = listOf("  █    ", " █     ", "██████ ", " █   █ ", "  █  █ ")
        val keepLeft = listOf(" █     ", "███    ", " █ █   ", "   █   ", "   █   ")
        val arrow = when (direction) {
            "左转", "左前", "左后" -> left
            "右转", "右前", "右后" -> left.map { it.reversed() }
            "靠左" -> keepLeft
            "靠右" -> keepLeft.map { it.reversed() }
            "环岛" -> listOf("  ███  ", " █   █ ", " █   █ ", "  ███  ", "   █   ")
            "到达" -> listOf("  ███  ", " █ █ █ ", "  ███  ", "   █   ", "  ███  ")
            "掉头" -> listOf("  ████ ", " █   █ ", " █   █ ", "███  █ ", " █   █ ")
            "直行" -> listOf("   █   ", "  ███  ", " █████ ", "   █   ", "   █   ")
            else -> List(5) { "       " }
        }
        val rows = grid()
        arrow.forEachIndexed { i, row -> put(rows, row, 2, i) }
        put(rows, if (meters <= 0) "现在" else "${meters.coerceAtMost(9999)}米", 12, 1)
        put(rows, direction, 12, 3)
        put(rows, roadLabel.trim(), 12, 4)
        return text(rows)
    }
}
