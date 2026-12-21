// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.glassly

import android.graphics.Bitmap
import android.os.Handler
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps a Glassly page alive on the lens and repaints it only when the content changes.
 *
 * Data comes from the local dsh-go-watch plugin (127.0.0.1:3081/state): navigation and lyrics.
 * While the assistant is answering, [setAssistant] puts the answer in the body area instead
 * of the lyrics, so one page carries both "where am I going" and "what did it say".
 */
internal class GlasslyController(
    private val transport: GlasslyLink.Transport,
    private val main: Handler,
    private val log: (String) -> Unit,
    private val status: (String) -> Unit,
    private val preview: (Bitmap?) -> Unit,
) {
    companion object {
        private const val BASE = "http://127.0.0.1:3081/state"
        private const val STALE_MS = 6_000L
        private const val POLL_MS = 350L
        private const val KEEPALIVE_MS = 40_000L
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "glassly-page").apply { isDaemon = true } }
    private val painter = LensPainter()
    private val link = GlasslyLink(transport, log)

    @Volatile private var running = false
    @Volatile private var lyricsOn = true
    @Volatile private var navOn = true
    @Volatile private var assistant = ""
    @Volatile private var lastSig = ""
    @Volatile private var lastStatus = ""

    var active: Boolean = false; private set
    val pageOpen get() = link.pageOpen

    /** The latest DIAG the glasses sent; null until the first QUERY has been answered. */
    val lastDiag: GlasslyWire.Diag? get() = link.lastDiag

    /** Called for every DIAG; diagnostics only, never queued as a reply to anything. */
    fun onDiag(handler: (GlasslyWire.Diag) -> Unit) { link.onDiag = handler }

    private var lastCanvas: LensCanvas? = null
    private var lastKeepalive = 0L
    private var failures = 0

    fun start(lyrics: Boolean = true, nav: Boolean = true) {
        if (running) { setFeatures(lyrics, nav); return }
        lyricsOn = lyrics
        navOn = nav
        running = true
        active = true
        lastSig = ""
        failures = 0
        log("Glassly 镜屏开始启动（歌词=$lyrics 导航=$nav）")
        worker.execute { loop() }
    }

    fun stop() {
        if (!running) return
        running = false
        active = false
        worker.execute {
            runCatching { link.closePage() }
            runCatching { link.close() }
        }
        main.post { preview(null); status("镜屏已关闭") }
        log("Glassly 镜屏已停止")
    }

    fun setFeatures(lyrics: Boolean, nav: Boolean) {
        lyricsOn = lyrics
        navOn = nav
        lastSig = ""
        log("Glassly 内容切换：歌词=$lyrics 导航=$nav")
    }

    fun setAssistant(text: String) {
        assistant = text.trim()
        lastSig = ""
    }

    /** Replies from the glasses (business 0xF0 payloads). */
    fun receive(payload: ByteArray) = link.onFrame(payload)

    fun keepaliveNow() = worker.execute { runCatching { link.keepalive() } }

    /**
     * The glasses' Glassly IDENT without starting the page loop, for the firmware page.
     * While the mirror runs the cached value is returned; otherwise one QUERY goes out.
     * A QUERY is read-only and idempotent, and a late IDENT left in the link inbox is
     * discarded by the next [GlasslyLink.query] drain, so this never disturbs the mirror.
     * Blocking — call it off the main thread.
     */
    fun probeIdent(): GlasslyWire.Ident? {
        if (running) return link.ident
        return runCatching {
            worker.submit(java.util.concurrent.Callable { link.query() }).get(6, TimeUnit.SECONDS)
        }.getOrNull()
    }

    /** Paints the current content locally without touching the glasses (layout check). */
    fun previewNow() = worker.execute {
        runCatching {
            val canvas = painter.draw(compose(fetch()))
            val bitmap = painter.preview(canvas)
            main.post { preview(bitmap) }
        }.onFailure { main.post { status("预览失败：${it.message}") } }
    }

    // ---- worker -------------------------------------------------------------

    private fun loop() {
        var nextAttempt = 0L
        while (running) {
            val now = System.currentTimeMillis()
            try {
                if (!link.pageOpen) {
                    if (now >= nextAttempt) {
                        report("打开页面…")
                        link.query() ?: throw IllegalStateException("眼镜未应答 IDENT")
                        link.openPage()
                        link.onGesture = { gesture -> log("镜屏手势：${gesture.label}") }
                        lastKeepalive = System.currentTimeMillis()
                        lastSig = ""
                        failures = 0
                    } else Thread.sleep(400)
                    continue
                }
                if (now - lastKeepalive >= KEEPALIVE_MS) {
                    link.keepalive()
                    lastKeepalive = now
                }
                val content = compose(fetch())
                if (content.signature != lastSig) {
                    val canvas = painter.draw(content)
                    val bitmap = painter.preview(canvas)
                    lastCanvas = canvas
                    val changed = runCatching { link.present(canvas) }.getOrElse { error ->
                        report("推帧失败：${error.message}")
                        throw error
                    }
                    lastSig = content.signature
                    failures = 0
                    main.post { preview(bitmap) }
                    report(
                        buildString {
                            append("镜屏运行中")
                            link.ident?.let { append(" · ${it.width}x${it.height}") }
                            append(" · 帧 ${link.presents}")
                            if (link.keyframes > 0) append("（关键帧 ${link.keyframes}）")
                            append(" · 最后 ${link.lastBytes} B")
                            if (!changed) append(" · 未变化")
                        }
                    )
                }
            } catch (error: Exception) {
                failures++
                report("镜屏异常：${error.message ?: error.javaClass.simpleName}")
                link.invalidate()
                runCatching { link.closePage() }
                // backoff: 1s, 2s, 4s, capped 10s — keeps a dead link from spinning
                nextAttempt = System.currentTimeMillis() + minOf(10_000L, 1_000L shl minOf(failures, 4))
                Thread.sleep(500)
            }
            Thread.sleep(POLL_MS)
        }
    }

    private fun compose(state: State): LensContent =
        LensContent(
            showNav = navOn,
            showLyrics = lyricsOn,
            navAction = if (navOn && state.navActive) state.navAction else "",
            navMeters = if (navOn && state.navActive) state.navMeters else -1,
            navRoad = if (navOn && state.navActive) state.navRoad else "",
            lyricCur = state.lyricCur,
            lyricTr = state.lyricTr,
            lyricNext = state.lyricNext,
            song = state.song,
            artist = state.artist,
            assistant = assistant,
            status = state.status,
        )

    private data class State(
        val navActive: Boolean = false,
        val navAction: String = "",
        val navMeters: Int = -1,
        val navRoad: String = "",
        val lyricCur: String = "",
        val lyricTr: String = "",
        val lyricNext: String = "",
        val song: String = "",
        val artist: String = "",
        val status: String = "镜屏待机",
    )

    private fun fetch(): State {
        val request = Request.Builder().url(BASE).get().build()
        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return State(status = "3081 未就绪")
                val root = JSONObject(response.body?.string().orEmpty())
                val nav = root.optJSONObject("nav")
                val lyric = root.optJSONObject("lyric")
                val song = root.optJSONObject("song")
                val fresh = nav != null && nav.optString("status") == "active" &&
                    nav.optLong("ageMs", Long.MAX_VALUE) <= STALE_MS
                State(
                    navActive = fresh,
                    navAction = if (fresh) nav!!.optString("action") else "",
                    navMeters = if (fresh) nav!!.optInt("distM", -1) else -1,
                    navRoad = if (fresh) nav!!.optString("road") else "",
                    lyricCur = lyric?.optString("cur").orEmpty(),
                    lyricTr = lyric?.optString("tr").orEmpty(),
                    lyricNext = lyric?.optString("next").orEmpty(),
                    song = song?.optString("title").orEmpty(),
                    artist = song?.optString("artist").orEmpty(),
                    status = if (fresh) "导航中" else "镜屏待机",
                )
            }
        } catch (_: Exception) {
            State(status = "等待 3081 插件")
        }
    }

    private fun report(text: String) {
        if (text == lastStatus) return
        lastStatus = text
        main.post { status(text) }
    }
}