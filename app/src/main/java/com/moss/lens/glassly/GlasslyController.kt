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
import java.util.concurrent.atomic.AtomicInteger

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
        private const val PROBE_WAIT_MS = 6_000L
        /** Two presents closer than this are folded into one: a page repainted faster than the
         *  panel settles reads as flicker, not as animation. */
        private const val MIN_PRESENT_MS = 260L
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
    /**
     * Counts the changes of the phone link (lost, made). What the [link] holds — page, zlib
     * context, IDENT — belongs to the connection it was learned on, so everything here is tagged
     * with the count it was valid for. Bumped on the main thread, read by the worker.
     */
    private val linkEpoch = AtomicInteger()
    /** The link count whose state the [link] holds now. Worker thread only writes it. */
    @Volatile private var adoptedEpoch = 0
    /** The link count on which an IDENT query last ended, answered or not. Worker thread only writes it. */
    @Volatile private var askedEpoch = -1
    /** IDENT queries that have ended, answered or not. */
    private val queryRounds = AtomicInteger()
    /** One per [start]: a loop that was stopped must not come back to life when the next one starts. */
    private val loopId = AtomicInteger()
    /** False while the phone link is down; the loop then polls nothing and paints nothing. */
    @Volatile private var linkUp = true
    /**
     * True while the App is in front. When it is not, the page is closed and nothing is pushed:
     * the stock launcher paints the same layer, and two writers on one layer is what the user
     * sees as the lens blinking. [lastPresentAt] folds presents that land too close together.
     */
    @Volatile private var foreground = true
    private var lastPresentAt = 0L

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
        val id = loopId.incrementAndGet()
        running = true
        active = true
        lastSig = ""
        failures = 0
        log("Glassly 镜屏开始启动（歌词=$lyrics 导航=$nav）")
        runCatching { worker.execute { loop(id) } }.onFailure {
            // close() was called: the service is going away.
            running = false
            active = false
        }
    }

    fun stop() {
        if (!running) return
        running = false
        active = false
        runCatching {
            worker.execute {
                runCatching { link.closePage() }
                // Ends this session only; the link serves the next start() and the firmware probe.
                runCatching { link.close() }
            }
        }
        main.post { preview(null); status("镜屏已关闭") }
        log("Glassly 镜屏已停止")
    }

    /**
     * The phone link to the glasses was lost. The page, the zlib context and the IDENT the link
     * holds are those of the old connection (the glasses may come back rebooted, reflashed, or be
     * another pair), so the loop drops them and asks again before it paints.
     */
    fun disconnected() {
        linkEpoch.incrementAndGet()
        linkUp = false
    }

    /**
     * The phone link is up again. The backoff of the failed attempts while it was away is dropped
     * and the glasses are asked at once, so whoever wants to know what is connected now
     * ([probeIdent]) gets this connection's answer in time.
     */
    fun connected() {
        linkEpoch.incrementAndGet()
        linkUp = true
    }

    /** Worker thread. Drops what belongs to an earlier connection; true when something was dropped. */
    private fun adoptLink(): Boolean {
        val epoch = linkEpoch.get()
        if (epoch == adoptedEpoch) return false
        // Close first, then publish: nobody may see the new count with the old IDENT.
        link.close()
        adoptedEpoch = epoch
        return true
    }

    /** Worker thread. One IDENT query, credited to the connection it was asked on. */
    private fun ask(): GlasslyWire.Ident? {
        val epoch = adoptedEpoch
        try {
            return link.query()
        } finally {
            // A query that straddles a link change says nothing about the new connection.
            if (linkEpoch.get() == epoch) askedEpoch = epoch
            queryRounds.incrementAndGet()
        }
    }

    /** The IDENT of the glasses connected now; null when they have not answered on this connection. */
    private fun freshIdent(): GlasslyWire.Ident? = if (askedEpoch == linkEpoch.get()) link.ident else null

    /** Service teardown: the loop ends at its next turn and the worker takes no more work. */
    fun close() {
        running = false
        active = false
        worker.shutdown()
    }

    /**
     * Called from the Activity's lifecycle. Leaving the foreground gives the lens back to the
     * stock launcher instead of fighting it for the same page, and returning repaints once.
     */
    fun setForeground(value: Boolean) {
        if (foreground == value) return
        foreground = value
        lastSig = ""
        log(if (value) "Glassly 回到前台，重新接管画面" else "Glassly 转入后台，让出画面")
    }

    fun setFeatures(lyrics: Boolean, nav: Boolean) {        lyricsOn = lyrics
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
     * While the mirror runs, the loop owns the link and its answer is used: after a lost phone
     * link this waits for the loop's fresh QUERY instead of returning what the previous
     * connection said. Otherwise one QUERY goes out here.
     * A QUERY is read-only and idempotent, and a late IDENT left in the link inbox is
     * discarded by the next [GlasslyLink.query] drain, so this never disturbs the mirror.
     * Blocking — call it off the main thread.
     */
    fun probeIdent(): GlasslyWire.Ident? {
        val deadline = System.currentTimeMillis() + PROBE_WAIT_MS
        if (!running) {
            // Nobody owns the link: ask here, on the worker.
            val asked = runCatching {
                worker.submit(java.util.concurrent.Callable { adoptLink(); ask() })
            }.getOrNull() ?: return null
            try {
                return asked.get(PROBE_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // A loop got onto the worker first and owns the link now; its answer is used below.
                asked.cancel(false)
            } catch (_: Exception) {
                return null
            }
        }
        // The loop owns the link. An IDENT it got on this connection is the answer.
        freshIdent()?.let { return it }
        // Otherwise wait until it has asked on this connection — answered or not — after now:
        // neither the previous connection's glasses nor "no Glassly" a moment before the answer
        // arrives is right.
        val round = queryRounds.get()
        while (running && System.currentTimeMillis() < deadline) {
            if (askedEpoch == linkEpoch.get() && (link.ident != null || queryRounds.get() != round)) break
            try { Thread.sleep(100) } catch (_: InterruptedException) { return null }
        }
        return freshIdent()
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

    private fun loop(id: Int) {
        var nextAttempt = 0L
        while (running && loopId.get() == id) {
            val now = System.currentTimeMillis()
            // Nothing to paint while the link is down: polling the plugin would keep fetching
            // directions for glasses that are not listening, and the first frame back would be
            // for a connection whose page no longer exists.
            if (!linkUp) { Thread.sleep(POLL_MS); continue }
            if (!foreground) {
                // Background: hand the page back and touch nothing. The stock launcher owns the
                // layer while we are not in front, and re-opening under it is what made it blink.
                if (link.pageOpen) runCatching { link.closePage() }
                Thread.sleep(POLL_MS)
                continue
            }
            try {
                if (adoptLink()) {
                    // Another connection: the old page and IDENT are gone; ask at once.
                    lastSig = ""
                    failures = 0
                    nextAttempt = 0L
                }
                if (!link.pageOpen) {
                    if (now >= nextAttempt) {
                        report("打开页面…")
                        ask() ?: throw IllegalStateException("眼镜未应答 IDENT")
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
                // stop() may have landed while fetch() was in flight: a late frame must not
                // reopen the page the user just switched off.
                if (!running || loopId.get() != id) break
                if (content.signature != lastSig &&
                    System.currentTimeMillis() - lastPresentAt >= MIN_PRESENT_MS) {
                    val canvas = painter.draw(content)
                    val bitmap = painter.preview(canvas)
                    lastCanvas = canvas
                    val changed = runCatching { link.present(canvas) }.getOrElse { error ->
                        report("推帧失败：${error.message}")
                        throw error
                    }
                    lastSig = content.signature
                    lastPresentAt = System.currentTimeMillis()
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