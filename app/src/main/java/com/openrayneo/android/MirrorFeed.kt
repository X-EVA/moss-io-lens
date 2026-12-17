// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * MirrorFeed — local, gateway-independent lens mirror source.
 *
 * Reads the dsh-go-watch plugin's read-only JSON at 127.0.0.1:3081/state and renders
 * one 20x5 lens frame. Two independent features:
 *   - Lyrics (top 2 rows, fixed): current line + translation / next line
 *   - Navigation (bottom 3 rows): arrow + distance + direction + road
 * Each can be toggled on/off. The frame is only emitted when at least one is on.
 *
 * This deliberately avoids the 3080 LLM gateway (slow/unstable); 3081 is a local
 * dumpsys aggregator with no model call in the path. All network I/O is on a
 * background thread; only the callback is posted to the caller's handler.
 */
internal class MirrorFeed(
    private val onFrame: (String, String) -> Unit,   // (frame20x5, statusText)
    private val post: (Runnable) -> Unit,
    private val onText: ((String, String) -> Unit)? = null,   // (hud text lines, statusText)
    private val onState: ((JSONObject) -> Unit)? = null,      // raw /state, for the in-app mirror preview
) {
    companion object {
        private const val BASE = "http://127.0.0.1:3081/state"
        private const val STALE_MS = 6_000L
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "mirror-feed").apply { isDaemon = true } }
    @Volatile private var running = false
    @Volatile private var pollMs = 400L
    @Volatile private var lastSig = ""
    // Independent feature switches (written from caller thread, read on worker via @Volatile).
    @Volatile var lyricsEnabled: Boolean = true
    @Volatile var navEnabled: Boolean = true

    fun start(intervalMs: Long = 400L) {
        if (running) return
        pollMs = intervalMs
        running = true
        VoiceDiag.log("MIRROR start poll=${pollMs}ms lyrics=$lyricsEnabled nav=$navEnabled")
        worker.execute { loop() }
    }

    fun stop() {
        running = false
        VoiceDiag.log("MIRROR stop")
    }

    fun setInterval(intervalMs: Long) { pollMs = intervalMs }
    fun setFeatures(lyrics: Boolean, nav: Boolean) {
        lyricsEnabled = lyrics; navEnabled = nav; lastSig = ""   // force a re-render
        VoiceDiag.log("MIRROR features lyrics=$lyrics nav=$nav")
    }

    /** Force the next poll to re-emit even if the signature is unchanged (used after yielding). */
    fun forceRefresh() { lastSig = "" }

    private fun loop() {
        while (running) {
            val t0 = System.currentTimeMillis()
            try {
                val req = Request.Builder().url(BASE).get().build()
                http.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        render(JSONObject(body))
                    }
                }
            } catch (_: Exception) { /* plugin off — stay quiet, retry next tick */ }
            val sleep = (pollMs - (System.currentTimeMillis() - t0)).coerceAtLeast(50L)
            try { Thread.sleep(sleep) } catch (_: InterruptedException) { break }
        }
    }

    /** Last raw /state payload: the local agent answers nav/lyrics questions from here (no model). */
    @Volatile var lastState: JSONObject? = null; private set

    private fun render(root: JSONObject) {
        lastState = root
        onState?.invoke(root)
        if (!lyricsEnabled && !navEnabled) return
        val nav = root.optJSONObject("nav")
        val lyric = root.optJSONObject("lyric")
        val song = root.optJSONObject("song")

        var direction = ""
        var meters = -1
        var road = ""
        if (navEnabled && nav != null && nav.optString("status") == "active" && nav.optLong("ageMs", Long.MAX_VALUE) <= STALE_MS) {
            direction = nav.optString("action")
            meters = nav.optInt("distM", -1)
            road = nav.optString("road")
        }
        val cur = if (lyricsEnabled) lyric?.optString("cur").orEmpty() else ""
        val tr = if (lyricsEnabled) lyric?.optString("tr").orEmpty() else ""
        val next = if (lyricsEnabled) lyric?.optString("next").orEmpty() else ""

        val sig = listOf(lyricsEnabled, navEnabled, direction, meters, road, cur, tr, next).joinToString("|")
        if (sig == lastSig) return
        lastSig = sig

        val frame = NavigationFrame.mirror(cur, tr, next, direction, meters, road, lyricsEnabled, navEnabled)
        val status = buildString {
            if (lyricsEnabled && cur.isNotBlank()) append("歌词 $cur")
            if (navEnabled && direction.isNotBlank()) { if (isNotEmpty()) append(" · "); append("导航 $direction ${meters}米") }
            if (isEmpty()) append("镜屏待机")
        }
        VoiceDiag.log("MIRROR frame L:${cur.take(8)} N:$direction/$meters road=${road.take(6)}")
        post(Runnable { onFrame(frame, status) })
        onText?.let { sink ->
            val hud = composeHud(direction, meters, road, cur, tr, next)
            post(Runnable { sink(hud, status) })
        }
    }

    /** Plain-text HUD for the teleprompter page: navigation first, lyrics under it. */
    private fun composeHud(direction: String, meters: Int, road: String, cur: String, tr: String, next: String): String {
        val lines = mutableListOf<String>()
        if (navEnabled && direction.isNotBlank()) {
            val arrow = when {
                direction.contains("掉头") -> "↺"
                direction.contains("环岛") -> "◍"
                direction.contains("微左") || direction.contains("稍左") -> "↖"
                direction.contains("微右") || direction.contains("稍右") -> "↗"
                direction.contains("左") -> "←"
                direction.contains("右") -> "→"
                direction.contains("到达") -> "◎"
                else -> "↑"
            }
            lines += "$arrow $direction" + if (meters >= 0) "  $meters 米" else ""
            if (road.isNotBlank()) lines += road
        }
        if (navEnabled && lyricsEnabled && lines.isNotEmpty() && (cur.isNotBlank() || next.isNotBlank())) lines += ""
        if (lyricsEnabled) {
            if (cur.isNotBlank()) lines += cur
            if (tr.isNotBlank() && tr != cur) lines += tr
            if (next.isNotBlank()) lines += next
        }
        return if (lines.isEmpty()) "镜屏待机\n（无歌词与导航）" else lines.joinToString("\n")
    }

}
