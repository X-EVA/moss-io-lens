// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.glassly

import com.moss.lens.ProtocolCodec
import org.json.JSONObject

/**
 * Business 0xF0 (Glassly CFW) wire format, phone side.
 *
 * The link rides the ordinary RayNeo RFCOMM frame: a 0xF0 frame's *payload* is a Glassly
 * packet `[opt][stream][chunk]` (control packets are `[0x10][stream][ctrl][arg?]`), and a
 * record `[flags][len u16 LE][crc u16 LE][body]` travels inside one or more packets.
 * Everything here is byte-compatible with the firmware's link.c / raster.c and with the
 * reference client (lens-native GlassesKit LensWire.swift).
 */
internal object GlasslyWire {
    const val BUSINESS = 0xF0

    // Packet option bits.
    const val OPT_LENS = 0x01
    const val OPT_CONTROL = 0x10
    const val OPT_END = 0x40
    const val OPT_RESET = 0x80

    // Record flags.
    // 反汇编 r111 的两处前置闸门：0x8FA554 要求 bit1 == 1，否则直接走 0x8FA87A 组 NACK。
    // 过了闸门之后 0x8FA5F4 起是一个逐位循环：
    //   tst r7, flags  (r7 从 1 起)  → 该位为 0 就 beq 回 0x8FA83C 把 r7 翻倍再看下一位
    //   谁先置位，r7 就是 lens；0x8FA60A 的 mla 用 r0 = r7-1 选第几套 0x9138 字节上下文
    // 于是：bit0 先中 → lens=1（上下文 0）；只有 bit1 中 → lens=2（上下文 1）。
    // 结论：0x02 只画右眼；0x03 画双眼（逐位循环对 lens=1、lens=2 各处理一次，各回一条 ACK）；
    // 0x01 会在 0x8FA554 的 bit1 闸门当场判死，所以左眼不能单独写 0x01。
    // 真机实测 0x03 一次推送收到 lens=1 与 lens=2 两条正向 ACK，间隔约 120 ms。
    const val REC_VALID = 0x02
    const val REC_RIGHT_EYE = 0x02
    /** 双目：bit0 先中出 lens=1，翻倍后 bit1 再中出 lens=2。 */
    const val REC_BOTH_EYES = 0x03
    /** 历史别名，语义同上；单独写 0x01 是过不了闸门的。 */
    const val REC_LEFT_EYE = 0x03
    const val REC_LEFT = 0x01
    const val REC_RIGHT = 0x02
    const val REC_BOTH = 0x03
    const val REC_COMPRESSED = 0x04
    const val REC_RESET_CONTEXT = 0x08

    // Control bytes.
    const val CTRL_QUERY = 1
    const val CTRL_PAGE_OPEN = 2
    const val CTRL_PAGE_CLOSE = 3
    const val CTRL_KEEPALIVE = 4

    // Reply kinds.
    const val RPL_ACK = 0x01
    const val RPL_NACK = 0x03
    const val RPL_PAGE = 0x13
    const val RPL_IDENT = 0x11
    const val RPL_DIAG = 0x15
    const val RPL_GESTURE = 0x07

    // Raster message kinds (the direct-framebuffer family).
    const val MSG_RASTER_BOX = 3
    const val MSG_RASTER_FULL = 6
    const val MSG_BUNDLE = 8
    const val MSG_CLEANUP = 11
    const val MSG_LENSES_DIFFER = 0x80
    /**
     * 一条记录能带的最大字节。台架 smoke 里被受理的记录是 4,647 B；真机上整帧 59 KB 作为
     * 单条记录发出去，模块直接 NACK（ordinal 0）。按 4 KB 切条，量级与台架一致。
     */
    const val MAX_MESSAGE = 4_096

    fun control(ctrl: Int, arg: Int? = null, stream: Int = 0): ByteArray =
        if (arg == null) byteArrayOf(OPT_CONTROL.toByte(), stream.toByte(), ctrl.toByte())
        else byteArrayOf(OPT_CONTROL.toByte(), stream.toByte(), ctrl.toByte(), arg.toByte())

    fun record(flags: Int, body: ByteArray, crc: Int): ByteArray {
        val out = ByteArray(5 + body.size)
        out[0] = flags.toByte()
        out[1] = (body.size and 0xff).toByte()
        out[2] = ((body.size ushr 8) and 0xff).toByte()
        out[3] = (crc and 0xff).toByte()
        out[4] = ((crc ushr 8) and 0xff).toByte()
        body.copyInto(out, 5)
        return out
    }

    /** `[flags][len][crc][body]` → packets `[opt][stream][chunk ≤ maxChunk]`. */
    fun packets(bytes: ByteArray, stream: Int, maxChunk: Int, opens: Boolean, closes: Boolean): List<ByteArray> {
        require(maxChunk > 0)
        val out = ArrayList<ByteArray>()
        var offset = 0
        while (true) {
            val end = minOf(offset + maxChunk, bytes.size)
            var opt = OPT_LENS
            // 定位 NACK：RESET 是模块进入新流的必要条件（去掉就变成沉默超时），
            // 但与 END 落在同一包时被拒，故拆包，见 GlasslyLink 的 chunk。
            if (offset == 0 && opens) opt = opt or OPT_RESET
            if (end == bytes.size && closes) opt = opt or OPT_END
            val packet = ByteArray(2 + end - offset)
            packet[0] = opt.toByte()
            packet[1] = stream.toByte()
            bytes.copyInto(packet, 2, offset, end)
            out += packet
            offset = end
            if (offset >= bytes.size) break
        }
        return out
    }

    fun crc16(bytes: ByteArray): Int = ProtocolCodec.crc16(bytes)

    /**
     * 记录体的 CRC。反汇编 r111 的 0x8FA5AC 起：`movw r0, #0xffff` 后进 8 次移位循环，
     * 多项式同为 0x1021，但**初值是 0xFFFF**。帧层（ProtocolCodec）用的是初值 0，两者不能混用。
     */
    fun recordCrc(bytes: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in bytes) {
            crc = crc xor ((byte.toInt() and 255) shl 8)
            repeat(8) { crc = ((crc shl 1) xor if (crc and 0x8000 != 0) 0x1021 else 0) and 0xffff }
        }
        return crc
    }

    // ---- replies -------------------------------------------------------------

    data class Ident(
        val version: Int,
        val width: Int,
        val height: Int,
        val maxChunk: Int,
        val storeKiB: Int,
        val revision: Int,
        val flags: Int,
        val name: String,
    ) {
        val acceptsZlib get() = flags and 0x01 != 0
        val isStereo get() = flags and 0x08 != 0
        val supportsRaster get() = flags and 0x10 != 0
        val isGlassly get() = name.startsWith("GLASSLYCFW-IO/")
    }

    data class PageState(val open: Boolean, val reason: Int) {
        val why: String
            get() = when (reason) {
                0 -> "ok"
                1 -> "启动器忙"
                2 -> "未配对"
                3 -> "租期到"
                4 -> "用户退出"
                5 -> "手机断链"
                else -> "原因 $reason"
            }
    }

    data class Ack(
        val stream: Int,
        val ordinal: Int,
        val lens: Int,
        val size: Int,
        val crc: Int,
        val negative: Boolean,
    )

    data class Gesture(val type: Int, val source: Int, val tick: Long) {
        val label: String
            get() = when (type) {
                0 -> "单击"
                1 -> "上滑"
                2 -> "下滑"
                3 -> "双击"
                11 -> "按住"
                12 -> "抬头"
                15 -> "低头"
                else -> "手势 $type"
            }
    }

    /**
     * DIAG, the firmware's diagnostics reply. Offsets follow lens-native's
     * `firmware/docs/PROTOCOL.md`:
     *
     * ```
     * [15][source u8][entry u32][ctx u32][uiModule u8][regRc i8][sendRc i8][timer u32][tick u32]
     *      [arena u32][free u32][largest u32][inuse u32][storeKiB u16]                 39 B
     *      [sceneRenders u32][sceneCopies u32][sceneLastMs u16][sceneMaxMs u16]        @39  rev 11
     *      [headEvents u32][headDirection u8][headAngle u8][headConfig u8]             @51  rev 13
     *      [headPitch i16][cfwHeadEvents u16][sensors u8][sensorRc i8]                 @58  rev 16
     *      [probe u8][neckPendingSuspend u8][neckStarted u8][neckResumed u8]
     *      [neckInitialized u8][neckHandlers u8][neckThresholdPending u8][neckBound u8]
     *      [smState u8][neckThreshold f32]                                              @64  rev 17
     *      [mic u8][rxMostUsed u8][rxDropped u16]                                      @77  rev 102
     *      [micModes 52 B]                                                             @81  rev 106
     *      [link 34 B]                                                                 @133 rev 107
     *      [dsp 15 B]                                                                  @167 rev 108
     * ```
     *
     * Older revisions send a shorter packet, so every block after the base is nullable and
     * gated on [raw]'s length; the heap fields need 39 bytes and read 0 below that.
     * r111 sends all of them (182 bytes). `source` 1 = straight from the RNLink RX callback,
     * 2 = queued from the LVGL message handler (proves the thread hop).
     */
    data class Diag(
        val source: Int,
        val entry: Long,
        val ctx: Long,
        val uiModule: Int,
        val regRc: Int,
        val sendRc: Int,
        val timer: Long,
        val tick: Long,
        val arena: Long,
        val free: Long,
        val largest: Long,
        val inuse: Long,
        val storeKiB: Int,
        val raw: ByteArray,
    ) {
        val length: Int get() = raw.size

        private fun u8(at: Int) = raw[at].toInt() and 0xff
        private fun i8(at: Int) = raw[at].toInt()
        private fun u16(at: Int) = (raw[at].toInt() and 0xff) or ((raw[at + 1].toInt() and 0xff) shl 8)
        private fun i16(at: Int) = u16(at).toShort().toInt()
        private fun u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)

        /** Revision 11, at byte 39: how much the scene was drawn and how long it took. */
        data class Scene(val renders: Long, val copies: Long, val lastMs: Int, val maxMs: Int)

        /** Revision 13, at byte 51: `headConfig` 0 unset, 1 stock applied, 2 no monitor, 3/4 write failed. */
        data class Head(val events: Long, val direction: Int, val angle: Int, val config: Int)

        /** Revision 16, at byte 58: `set` is 1 compass, 2 head, 4 IMU; `rc` the last start result. */
        data class Sensors(val pitch: Int, val cfwHeadEvents: Int, val set: Int, val rc: Int)

        /** Revision 17, at byte 64: the stock neck monitor's state; `probe` 255 = rpmsg endpoint unbound. */
        data class Neck(
            val probe: Int, val pendingSuspend: Int, val started: Int, val resumed: Int,
            val initialized: Int, val handlers: Int, val thresholdPending: Int, val bound: Int,
            val smState: Int, val threshold: Float,
        )

        /** lens-native revision 102, at byte 77: the microphone and RX uplink counters. */
        data class Mic(val mic: Int, val rxMostUsed: Int, val rxDropped: Int)

        /** lens-native revision 107, at byte 133: the air link. `rate` 0xFF = no stream in force. */
        data class Link(
            val interval: Int, val latency: Int, val timeout: Int, val reports: Int,
            val asked: Int, val asks: Int, val mtu: Int, val txPhy: Int, val rxPhy: Int,
            val rate: Int, val boundFrames: Int, val bits: Int, val purged: Int,
            val q0Now: Int, val q0Max: Int, val q1Now: Int, val dropped: Long,
            val crownRemainder: Int, val crownDetentsDropped: Int,
        )

        /** lens-native revision 108, at byte 167: what the stock knows about the audio DSP. */
        data class Dsp(
            val frames: Long, val clock: Long, val sent: Int, val taken: Int,
            val asked: Int, val user: Int, val level: Int,
        )

        val scene: Scene? get() = if (raw.size >= 51) Scene(u32(39), u32(43), u16(47), u16(49)) else null
        val head: Head? get() = if (raw.size >= 58) Head(u32(51), u8(55), u8(56), u8(57)) else null
        val sensors: Sensors? get() = if (raw.size >= 64) Sensors(i16(58), u16(60), u8(62), i8(63)) else null
        val neck: Neck? get() = if (raw.size >= 77) Neck(
            u8(64), u8(65), u8(66), u8(67), u8(68), u8(69), u8(70), u8(71), u8(72),
            Float.fromBits(u32(73).toInt()),
        ) else null
        val mic: Mic? get() = if (raw.size >= 81) Mic(u8(77), u8(78), u16(79)) else null

        /** lens-native revision 106, at byte 81: 52 bytes of microphone-mode state, left raw. */
        val micModes: ByteArray? get() = if (raw.size >= 133) raw.copyOfRange(81, 133) else null
        val link: Link? get() = if (raw.size >= 167) Link(
            u16(133), u16(135), u16(137), u16(139), u16(141), u16(143), u16(145),
            u8(147), u8(148), u8(149), u8(150), u8(151), u8(152),
            u16(153), u16(155), u16(157), u32(159), i16(163), u16(165),
        ) else null
        val dsp: Dsp? get() = if (raw.size >= 182) Dsp(
            u32(167), u32(171), u16(175), u16(177), u8(179), u8(180), u8(181),
        ) else null

        /** Flattened for the MCP `glassly_status` tool; a block the firmware did not send is omitted. */
        fun toJson(): JSONObject {
            val out = JSONObject()
                .put("length", length)
                .put("source", source)
                .put("entry", "0x%08x".format(entry))
                .put("ctx", ctx)
                .put("uiModule", uiModule)
                .put("regRc", regRc)
                .put("sendRc", sendRc)
                .put("timer", timer)
                .put("tick", tick)
                .put("arena", arena)
                .put("free", free)
                .put("largest", largest)
                .put("inuse", inuse)
                .put("storeKiB", storeKiB)
            scene?.let { out.put("scene", JSONObject().put("renders", it.renders).put("copies", it.copies).put("lastMs", it.lastMs).put("maxMs", it.maxMs)) }
            head?.let { out.put("head", JSONObject().put("events", it.events).put("direction", it.direction).put("angle", it.angle).put("config", it.config)) }
            sensors?.let { out.put("sensors", JSONObject().put("pitch", it.pitch).put("cfwHeadEvents", it.cfwHeadEvents).put("set", it.set).put("rc", it.rc)) }
            neck?.let {
                out.put("neck", JSONObject()
                    .put("probe", it.probe).put("pendingSuspend", it.pendingSuspend)
                    .put("started", it.started).put("resumed", it.resumed)
                    .put("initialized", it.initialized).put("handlers", it.handlers)
                    .put("thresholdPending", it.thresholdPending).put("bound", it.bound)
                    .put("smState", it.smState).put("threshold", it.threshold.toDouble()))
            }
            mic?.let { out.put("mic", JSONObject().put("mic", it.mic).put("rxMostUsed", it.rxMostUsed).put("rxDropped", it.rxDropped)) }
            micModes?.let { out.put("micModesBytes", it.size) }
            link?.let {
                out.put("link", JSONObject()
                    .put("interval", it.interval).put("latency", it.latency).put("timeout", it.timeout)
                    .put("reports", it.reports).put("asked", it.asked).put("asks", it.asks).put("mtu", it.mtu)
                    .put("txPhy", it.txPhy).put("rxPhy", it.rxPhy)
                    .put("rate", if (it.rate == 0xFF) "none" else it.rate)
                    .put("boundFrames", it.boundFrames).put("bits", it.bits).put("purged", it.purged)
                    .put("q0Now", it.q0Now).put("q0Max", it.q0Max).put("q1Now", it.q1Now)
                    .put("dropped", it.dropped)
                    .put("crownRemainder", it.crownRemainder)
                    .put("crownDetentsDropped", it.crownDetentsDropped))
            }
            dsp?.let {
                out.put("dsp", JSONObject()
                    .put("frames", it.frames).put("clock", it.clock)
                    .put("sent", it.sent).put("taken", it.taken)
                    .put("asked", it.asked).put("user", it.user).put("level", it.level))
            }
            return out
        }
    }

    sealed interface Reply {
        data class IdentReply(val ident: Ident) : Reply
        data class PageReply(val state: PageState) : Reply
        data class AckReply(val ack: Ack) : Reply
        data class GestureReply(val gesture: Gesture) : Reply
        data class DiagReply(val diag: Diag) : Reply
        data class Other(val kind: Int) : Reply
    }

    fun parse(payload: ByteArray): Reply {
        val kind = payload.firstOrNull()?.toInt()?.and(0xff) ?: return Reply.Other(0)
        return when {
            (kind == RPL_ACK || kind == RPL_NACK) && payload.size >= 9 -> Reply.AckReply(
                Ack(
                    stream = payload[1].toInt() and 0xff,
                    ordinal = le16(payload, 2),
                    lens = payload[4].toInt() and 0xff,
                    size = le16(payload, 5),
                    crc = le16(payload, 7),
                    negative = kind == RPL_NACK,
                )
            )
            kind == RPL_PAGE && payload.size >= 3 ->
                Reply.PageReply(PageState(payload[1].toInt() != 0, payload[2].toInt() and 0xff))
            kind == RPL_IDENT && payload.size >= 13 -> {
                val nameBytes = payload.copyOfRange(13, payload.size)
                val nul = nameBytes.indexOfFirst { it == 0.toByte() }.let { if (it < 0) nameBytes.size else it }
                Reply.IdentReply(
                    Ident(
                        version = payload[1].toInt() and 0xff,
                        width = le16(payload, 2),
                        height = le16(payload, 4),
                        maxChunk = le16(payload, 6),
                        storeKiB = le16(payload, 8),
                        revision = le16(payload, 10),
                        flags = payload[12].toInt() and 0xff,
                        name = String(nameBytes, 0, nul, Charsets.UTF_8),
                    )
                )
            }
            kind == RPL_GESTURE && payload.size >= 7 -> Reply.GestureReply(
                Gesture(
                    type = payload[1].toInt() and 0xff,
                    source = payload[2].toInt() and 0xff,
                    tick = le32(payload, 3),
                )
            )
            kind == RPL_DIAG && payload.size >= 21 -> Reply.DiagReply(
                Diag(
                    source = payload[1].toInt() and 0xff,
                    entry = le32(payload, 2),
                    ctx = le32(payload, 6),
                    uiModule = payload[10].toInt() and 0xff,
                    regRc = payload[11].toInt(),
                    sendRc = payload[12].toInt(),
                    timer = le32(payload, 13),
                    tick = le32(payload, 17),
                    // The heap block arrived with revision 10; a shorter packet still parses.
                    arena = if (payload.size >= 39) le32(payload, 21) else 0L,
                    free = if (payload.size >= 39) le32(payload, 25) else 0L,
                    largest = if (payload.size >= 39) le32(payload, 29) else 0L,
                    inuse = if (payload.size >= 39) le32(payload, 33) else 0L,
                    storeKiB = if (payload.size >= 39) le16(payload, 37) else 0,
                    raw = payload,
                )
            )
            else -> Reply.Other(kind)
        }
    }

    private fun le16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun le32(bytes: ByteArray, at: Int): Long =
        (le16(bytes, at).toLong()) or (le16(bytes, at + 2).toLong() shl 16)
}