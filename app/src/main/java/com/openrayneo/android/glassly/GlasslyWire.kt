// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.glassly

import com.openrayneo.android.ProtocolCodec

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
    const val MAX_MESSAGE = 65_535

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

    data class Diag(val source: Int, val uiModule: Int, val tick: Long, val raw: ByteArray)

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
                    uiModule = payload[10].toInt() and 0xff,
                    tick = le32(payload, 17),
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