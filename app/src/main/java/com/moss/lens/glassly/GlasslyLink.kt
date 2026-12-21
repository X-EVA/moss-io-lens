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

    var presents = 0; private set
    var keyframes = 0; private set
    var nacks = 0; private set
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
            sendMessages(canvas.keyframe(frameId).messages)
            shown = canvas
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
        val crc = GlasslyWire.crc16(message)
        var flags = lenses
        if (resetNext) flags = flags or GlasslyWire.REC_RESET_CONTEXT
        var body = message
        val d = deflater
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
        val lenses = if (found.isStereo) GlasslyWire.REC_BOTH else GlasslyWire.REC_LEFT
        val lensIds = if (found.isStereo) listOf(1, 2) else listOf(1)
        val chunk = maxOf(1, found.maxChunk)
        var stream = 0
        messages.forEachIndexed { index, message ->
            val record = makeRecord(message, lenses)
            val packets = GlasslyWire.packets(record.wire, stream, chunk,
                opens = index == 0, closes = index == messages.size - 1)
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
            if (left <= 0) throw IllegalStateException("等待 ACK 超时")
            val reply = awaitReply(left) { it is GlasslyWire.Reply.AckReply }
                as? GlasslyWire.Reply.AckReply ?: throw IllegalStateException("等待 ACK 超时")
            val ack = reply.ack
            if (ack.stream != stream || ack.ordinal != ordinal) continue
            if (ack.negative) throw IllegalStateException("眼镜 NACK（ordinal $ordinal）")
            if (ack.size != record.size || ack.crc != record.crc) {
                throw IllegalStateException("ACK 校验不符（ordinal $ordinal）")
            }
            pending.remove(ack.lens)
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