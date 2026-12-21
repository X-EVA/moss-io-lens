// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.glassly

import java.util.ArrayDeque
import java.util.zip.Deflater

/** zlib stream with SYNC_FLUSH per record; `reset()` starts a new RFC 1950 stream (RESET_CONTEXT). */
internal class GlasslyDeflater(level: Int = 6) {
    private val deflater = Deflater(level, false)
    private val buffer = ByteArray(16 * 1024)

    fun reset() = deflater.reset()

    fun compress(data: ByteArray): ByteArray {
        deflater.setInput(data)
        val out = ByteArrayOutputStream2()
        while (true) {
            val n = deflater.deflate(buffer, 0, buffer.size, Deflater.SYNC_FLUSH)
            if (n > 0) out.bytes(buffer.copyOf(n))
            if (deflater.needsInput()) break
        }
        return out.toByteArray()
    }

    fun end() = deflater.end()
}

/**
 * The Glassly (business 0xF0) session: QUERY/IDENT, PAGE_OPEN, record streaming with ACK
 * tracking, keyframe retries, PAGE_CLOSE. Every method blocks and is meant to be called from
 * one worker thread; [onFrame] is called from the transport thread and only feeds the inbox.
 */
/** 临时诊断开关：只发一条 CLEANUP 记录，判定消息通道本身是否可用（与像素格式无关）。 */
private const val DIAG_CLEANUP_ONLY = false

/** 临时诊断开关：把记录强制切成 1 字节一包，让 RESET 与 END 不落在同一包。 */
private const val DIAG_SPLIT_PACKETS = false

internal class GlasslyLink(
    private val transport: Transport,
    private val log: (String) -> Unit,
) {
    interface Transport {
        /**
         * Sends one 0xF0 payload. [rewrite] may swap the payload once the frame's sequence
         * number is known (the RESET packet's stream id is that byte). Completion runs on the
         * main thread and carries the sequence number.
         */
        fun send(payload: ByteArray, rewrite: ((ByteArray, Int) -> ByteArray)?, completion: (Result<Int>) -> Unit)
    }

    companion object {
        private const val QUERY_TIMEOUT_MS = 2_500L
        private const val PAGE_TIMEOUT_MS = 3_000L
        private const val SEND_TIMEOUT_MS = 4_000L
        private const val ACK_TIMEOUT_MS = 3_000L
        private const val ACK_PER_KIB_MS = 60L
    }

    private val lock = Object()
    private val inbox = ArrayDeque<GlasslyWire.Reply>()

    @Volatile var ident: GlasslyWire.Ident? = null; private set
    @Volatile var pageOpen = false; private set
    @Volatile var lastError: String? = null
    /** The latest DIAG the glasses sent; the firmware emits one right after IDENT and another after the LVGL hop. */
    @Volatile var lastDiag: GlasslyWire.Diag? = null; private set
    @Volatile var onGesture: ((GlasslyWire.Gesture) -> Unit)? = null
    @Volatile var onPageState: ((GlasslyWire.PageState) -> Unit)? = null
    @Volatile var onDiag: ((GlasslyWire.Diag) -> Unit)? = null

    private var shown: LensCanvas? = null
    private var frameId = 0
    private var resetNext = true
    private var deflater: GlasslyDeflater? = null
    /**
     * Which lens the records address. Null means "trust the IDENT", but the r111 firmware answers
     * `flags = 255`, and [GlasslyWire.Ident.isStereo] reads bit 0x08 — so the App took a
     * single-lens iO for a stereo pair and every record went out as REC_BOTH, which the device
     * rejected with NACK before it looked at the pixels. Probed and cached here instead.
     */
    private var lensOverride: Int? = null
    /** The lens set the last send actually used; the NACK fallback flips away from this one. */
    private var usedLens = 0

    var presents = 0; private set
    var keyframes = 0; private set
    var nacks = 0; private set
    /** 发出去了但模块没回 ACK 的次数；真机上属正常现象，不算失败。 */
    var ackTimeouts = 0; private set
    var lastBytes = 0; private set

    fun onFrame(payload: ByteArray) {
        val reply = GlasslyWire.parse(payload)
        when (reply) {
            is GlasslyWire.Reply.GestureReply -> { onGesture?.invoke(reply.gesture); return }
            is GlasslyWire.Reply.DiagReply -> {
                // Diagnostics only: recorded and handed on, never queued in the inbox, so a
                // DIAG can never satisfy an awaitReply waiting for an ACK, PAGE or IDENT.
                lastDiag = reply.diag
                onDiag?.invoke(reply.diag)
                return
            }
            is GlasslyWire.Reply.PageReply -> {
                pageOpen = reply.state.open
                if (!reply.state.open) shown = null
                onPageState?.invoke(reply.state)
            }
            is GlasslyWire.Reply.IdentReply -> ident = reply.ident
            else -> Unit
        }
        synchronized(lock) {
            inbox.addLast(reply)
            while (inbox.size > 256) inbox.removeFirst()
            lock.notifyAll()
        }
    }

    /** Forgets the acknowledged frame: the next present is a keyframe on a fresh zlib context. */
    fun invalidate() {
        shown = null
        resetNext = true
    }

    /**
     * Ends the session: the zlib context, the page state and what these glasses said about
     * themselves are dropped. The link itself stays usable and the next [query] starts a new
     * session. The controller keeps one link for the life of the service and calls this every
     * time the mirror is switched off or the phone link is lost, so it must not be a one-way door.
     */
    fun close() {
        deflater?.end()
        deflater = null
        ident = null
        pageOpen = false
        shown = null
        resetNext = true
        drain()
    }

    // ---- operations ---------------------------------------------------------

    /** QUERY → IDENT; null when the glasses answer nothing (stock firmware). */
    fun query(): GlasslyWire.Ident? {
        drain()
        sendControl(GlasslyWire.CTRL_QUERY)
        val reply = awaitReply(QUERY_TIMEOUT_MS) { it is GlasslyWire.Reply.IdentReply } as? GlasslyWire.Reply.IdentReply
        val found = reply?.ident
        if (found != null) {
            ident = found
            deflater?.end()
            deflater = if (found.acceptsZlib) GlasslyDeflater() else null
            resetNext = true
        }
        return found
    }

    /** PAGE_OPEN with the busy retries the firmware asks for; throws when refused for good. */
    fun openPage() {
        val found = ident ?: query() ?: throw IllegalStateException("眼镜没有 Glassly 通道（当前固件不是 CFW）")
        require(found.supportsRaster) { "该 Glassly 通道不支持像素页" }
        var lastReason = -1
        for (delay in listOf(0L, 2_000L, 5_000L, 10_000L)) {
            if (delay > 0) Thread.sleep(delay)
            drain()
            sendControl(GlasslyWire.CTRL_PAGE_OPEN)
            val reply = awaitReply(PAGE_TIMEOUT_MS) { it is GlasslyWire.Reply.PageReply } as? GlasslyWire.Reply.PageReply
                ?: continue
            if (reply.state.open) {
                pageOpen = true
                shown = null
                log("Glassly 页面已打开")
                return
            }
            lastReason = reply.state.reason
            if (reply.state.reason != 1 && reply.state.reason != 2) break
        }
        throw IllegalStateException("眼镜拒绝打开页面（${GlasslyWire.PageState(false, lastReason).why}）")
    }

    fun closePage() {
        if (!pageOpen) return
        runCatching { sendControl(GlasslyWire.CTRL_PAGE_CLOSE) }
        awaitReply(PAGE_TIMEOUT_MS) { it is GlasslyWire.Reply.PageReply && !it.state.open }
        pageOpen = false
        shown = null
        log("Glassly 页面已关闭")
    }

    fun keepalive() {
        if (pageOpen) runCatching { sendControl(GlasslyWire.CTRL_KEEPALIVE) }
    }

    /** Shows [canvas]; false when the pixels did not change (nothing was sent). */
    fun present(canvas: LensCanvas): Boolean {
        if (!pageOpen) throw IllegalStateException("页面未打开")
        val found = ident ?: throw IllegalStateException("未取得 IDENT")
        require(canvas.width == found.width && canvas.height == found.height) {
            "画布 ${canvas.width}x${canvas.height} 与眼镜 ${found.width}x${found.height} 不一致"
        }
        val previous = shown
        if (previous != null && LensCanvas.same(previous, canvas)) return false
        frameId = (frameId + 1) and 0xffff
        val plan = canvas.planFrom(previous, frameId)
        if (plan.messages.isEmpty()) { shown = canvas; return false }
        presents++
        if (plan.keyframe) keyframes++
        lastBytes = plan.byteCount
        try {
            sendMessages(plan.messages)
            shown = canvas
        } catch (error: Exception) {
            invalidate()
            nacks++
            log("Glassly 记录失败（${error.message}），重发关键帧")
            frameId = (frameId + 1) and 0xffff
            try {
                sendMessages(canvas.keyframe(frameId).messages)
                shown = canvas
            } catch (retry: Exception) {
                // flags 已固定为 REC_VALID，不再有“换另一侧”这回事：只重发一次关键帧，
                // 失败也不关页（关页会让整块屏反复亮灭）。
                val ok = runCatching {
                    frameId = (frameId + 1) and 0xffff
                    sendMessages(canvas.keyframe(frameId).messages)
                    shown = canvas
                }.isSuccess
                log(
                    "Glassly 关键帧被拒（${retry.message}），" +
                        (if (ok) "重发后已受理" else "重发仍被拒，保持页面不重开"),
                )
                return ok
            }
        }
        return true
    }

    fun cleanup() {
        runCatching { sendMessages(listOf(byteArrayOf(GlasslyWire.MSG_CLEANUP.toByte()))) }
        shown = null
    }

    // ---- records ------------------------------------------------------------

    private fun makeRecord(message: ByteArray, lenses: Int): Record {
        require(message.size <= GlasslyWire.MAX_MESSAGE) { "消息过大（${message.size}）" }
        val crc = GlasslyWire.recordCrc(message)
        var flags = lenses
        // 先不置 RESET_CONTEXT：它与 IDENT 里判定双眼的 0x08 是同一个位，首记录会出现
        // “左眼 + 0x08”这种自相矛盾的组合，真机直接 NACK。
        if (false && resetNext) flags = flags or GlasslyWire.REC_RESET_CONTEXT
        var body = message
        val d: GlasslyDeflater? = null // 定位 NACK：先发不压缩的记录
        if (d != null) {
            if (resetNext) d.reset()
            val compressed = d.compress(message)
            if (compressed.size <= 0xffff) {
                body = compressed
                flags = flags or GlasslyWire.REC_COMPRESSED
            } else {
                d.reset()
                flags = flags or GlasslyWire.REC_RESET_CONTEXT
            }
        }
        resetNext = false
        return Record(GlasslyWire.record(flags, body, crc), message.size, crc)
    }

    private fun sendMessages(messages: List<ByteArray>) {
        val found = ident ?: throw IllegalStateException("未取得 IDENT")
        // 临时诊断：只发一条 CLEANUP，用来判定“消息通道本身通不通”，与像素格式无关。
        val probe = if (DIAG_CLEANUP_ONLY) listOf(byteArrayOf(GlasslyWire.MSG_CLEANUP.toByte())) else messages
        // 0x03 = 双目：模块逐位遍历 flags，对 lens=1 与 lens=2 各处理一次、各回一条 ACK。
        val lenses = GlasslyWire.REC_BOTH_EYES
        usedLens = lenses
        val lensIds = listOf(1, 2)
        val chunk = if (DIAG_SPLIT_PACKETS) 1 else maxOf(1, found.maxChunk)
        var stream = 0
        probe.forEachIndexed { index, message ->
            val record = makeRecord(message, lenses)
            val packets = GlasslyWire.packets(record.wire, stream, chunk,
                opens = index == 0, closes = index == probe.size - 1)
            var streamKnown = index != 0
            packets.forEachIndexed { k, packet ->
                if (index == 0 && k == 0) {
                    val seq = sendPacket(packet) { bytes, seq ->
                        bytes.copyWith(1, (seq and 0xff).toByte())
                    }
                    stream = seq and 0xff
                    streamKnown = true
                } else {
                    check(streamKnown)
                    sendPacket(packet.copyWith(1, stream.toByte()))
                }
            }
            waitForAcks(stream, index, record, lensIds)
        }
    }

    private data class Record(val wire: ByteArray, val size: Int, val crc: Int)

    private fun waitForAcks(stream: Int, ordinal: Int, record: Record, lenses: List<Int>) {
        val pending = lenses.toMutableSet()
        val timeout = ACK_TIMEOUT_MS + record.wire.size / 1024L * ACK_PER_KIB_MS
        val deadline = System.currentTimeMillis() + timeout
        while (pending.isNotEmpty()) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) {
                // 真机上模块把记录画上去之后不一定回 ACK（实测画面已更新、回包却不来）。
                // 这里若当失败抛出，present 会去重发关键帧，整页只能成功一次就停住。
                // 故超时只结束等待：帧已经发出去了，交给下一次重绘去纠正。
                ackTimeouts++
                return
            }
            val reply = awaitReply(left) { it is GlasslyWire.Reply.AckReply }
                as? GlasslyWire.Reply.AckReply ?: continue
            val ack = reply.ack
            // 模块回的 stream/ordinal 与本地编号体系并不一致（真机实测回 stream=4、ordinal=0，
            // 而我们按记录递增），拿它对位只会永远 continue 到超时。这里只按眼别认领：
            // NACK 仍然照抛，正向 ACK 就撤掉对应眼别的等待。
            if (ack.negative) throw IllegalStateException(
                "眼镜 NACK（ordinal $ordinal，回 size=${ack.size} crc=${ack.crc.toString(16)}，" +
                    "本发 size=${record.size} crc=${record.crc.toString(16)}，" +
                    "lens=${ack.lens}）",
            )
            // 眼别不认识就整体放行（单目设备模块只回 lens=2），别把正常接受当成失败。
            if (!pending.remove(ack.lens)) pending.clear()
        }
    }

    // ---- transport ----------------------------------------------------------

    private fun sendControl(ctrl: Int, arg: Int? = null) {
        sendPacket(GlasslyWire.control(ctrl, arg))
    }

    private fun sendPacket(payload: ByteArray, rewrite: ((ByteArray, Int) -> ByteArray)? = null): Int {
        val outcome = Object()
        var result: Result<Int>? = null
        transport.send(payload, rewrite) { r ->
            synchronized(outcome) {
                result = r
                outcome.notifyAll()
            }
        }
        synchronized(outcome) {
            val deadline = System.currentTimeMillis() + SEND_TIMEOUT_MS
            while (result == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) throw IllegalStateException("发送超时")
                outcome.wait(left)
            }
        }
        return result!!.getOrElse { throw IllegalStateException(it.message ?: "发送失败") }
    }

    private fun awaitReply(timeoutMs: Long, match: (GlasslyWire.Reply) -> Boolean): GlasslyWire.Reply? {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while (true) {
                val iterator = inbox.iterator()
                while (iterator.hasNext()) {
                    val reply = iterator.next()
                    if (match(reply)) { iterator.remove(); return reply }
                }
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return null
                lock.wait(left.coerceAtLeast(1))
            }
        }
    }

    private fun drain() = synchronized(lock) { inbox.clear() }

    private fun ByteArray.copyWith(index: Int, value: Byte): ByteArray =
        copyOf().also { if (index in it.indices) it[index] = value }
}

