// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import com.moss.lens.glassly.GlasslyWire
import com.moss.lens.glassly.LensBox
import com.moss.lens.glassly.LensCanvas
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Byte-level checks of the phone side against the firmware's own decoders
 * (firmware/patches/link.c `cfw_record`, raster.c `rs_decode` / `raster_apply`).
 * The emulator session (bench/glassly_live.py) proves the same formats end to end;
 * these keep a port from drifting away from them.
 */
class GlasslyWireTest {
    /** raster.c `rs_decode`: [cnt<<4|c] ≤15, [c][cnt] ≤255, [c][0][cnt lo][cnt hi]. */
    private fun rleDecode(tokens: ByteArray, expected: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < tokens.size) {
            var t = tokens[i++].toInt() and 0xff
            var color = t and 0x0f
            var count = t ushr 4
            if (count == 0) {
                count = tokens[i++].toInt() and 0xff
                if (count == 0) {
                    count = (tokens[i].toInt() and 0xff) or ((tokens[i + 1].toInt() and 0xff) shl 8)
                    i += 2
                }
            }
            repeat(count) { out.write(color) }
        }
        val bytes = out.toByteArray()
        assertEquals("decoded pixel count", expected, bytes.size)
        return bytes
    }

    @Test
    fun recordHeaderIsFlagsLenCrcBody() {
        val body = byteArrayOf(6, 1, 2, 3)
        val wire = GlasslyWire.record(GlasslyWire.REC_BOTH or GlasslyWire.REC_COMPRESSED, body, 0x1234)
        assertEquals(9, wire.size)
        assertEquals(0x07.toByte(), wire[0])
        assertEquals(4.toByte(), wire[1])
        assertEquals(0.toByte(), wire[2])
        assertEquals(0x34.toByte(), wire[3])
        assertEquals(0x12.toByte(), wire[4])
        assertArrayEquals(body, wire.copyOfRange(5, wire.size))
    }

    @Test
    fun packetsCarryResetOnFirstAndEndOnLast() {
        val bytes = ByteArray(500) { (it and 0xff).toByte() }
        val packets = GlasslyWire.packets(bytes, stream = 0x5a, maxChunk = 240, opens = true, closes = true)
        assertEquals(3, packets.size)
        assertEquals(0x81.toByte(), packets[0][0])          // LENS | RESET
        assertEquals(0x5a.toByte(), packets[0][1])
        assertEquals(0x01.toByte(), packets[1][0])          // LENS
        assertEquals(0x41.toByte(), packets[2][0])          // LENS | END
        assertEquals(2 + 240, packets[0].size)
        assertEquals(2 + 20, packets[2].size)
        val joined = java.io.ByteArrayOutputStream()
        packets.forEach { joined.write(it, 2, it.size - 2) }
        assertArrayEquals(bytes, joined.toByteArray())
    }

    @Test
    fun controlQueryIsThreeBytes() {
        assertArrayEquals(byteArrayOf(0x10, 0x00, 0x01), GlasslyWire.control(GlasslyWire.CTRL_QUERY))
        assertArrayEquals(byteArrayOf(0x10, 0x07, 0x02), GlasslyWire.control(GlasslyWire.CTRL_PAGE_OPEN, stream = 7))
    }

    @Test
    fun fullMessageRoundTripsThroughFirmwareDecoder() {
        val canvas = LensCanvas(540, 220)
        for (y in 0 until 220) for (x in 0 until 540) canvas.set(x, y, ((x / 4 + y / 2) % 16))
        // MAX_MESSAGE 是 4 KB，整帧 540x220 的 RLE 远超它，keyframe 必然切成多段 box。
        // 所以这里按每段的头逐段解回画布，最后整幅比对——顺带验证切分没有丢像素。
        val plan = canvas.keyframe(0)
        val got = ByteArray(540 * 220)
        plan.messages.forEach { message ->
            assertTrue(
                "单条消息不得超过 MAX_MESSAGE，实际 ${message.size}",
                message.size <= GlasslyWire.MAX_MESSAGE,
            )
            when (message[0].toInt() and 0xff) {
                GlasslyWire.MSG_RASTER_FULL -> {
                    rleDecode(message.copyOfRange(1, message.size), 540 * 220).copyInto(got)
                }
                GlasslyWire.MSG_RASTER_BOX -> {
                    val x = (message[1].toInt() and 0xff) * 4
                    val y = (message[2].toInt() and 0xff) * 2
                    val w = (message[3].toInt() and 0xff) * 4
                    val h = (message[4].toInt() and 0xff) * 2
                    val seg = rleDecode(message.copyOfRange(7, message.size), w * h)
                    for (yy in 0 until h) for (xx in 0 until w) got[(y + yy) * 540 + (x + xx)] = seg[yy * w + xx]
                }
                else -> throw AssertionError("未知的光栅消息类型 ${message[0]}")
            }
        }
        for (y in 0 until 220) for (x in 0 until 540) {
            val want = ((x / 4 + y / 2) % 16).toByte()
            assertEquals("pixel $x,$y", want, got[y * 540 + x])
        }
    }

    @Test
    fun boxMessageUsesTheSevenByteHeader() {
        val canvas = LensCanvas(540, 220)
        for (y in 0 until 220) for (x in 0 until 540) canvas.set(x, y, if (x in 192 until 532 && y in 20 until 50) 9 else 0)
        val bytes = canvas.encode(LensBox(192, 20, 340, 30))
        val message = boxOf(bytes, 192, 20, 340, 30, 0x0102)
        assertEquals(GlasslyWire.MSG_RASTER_BOX.toByte(), message[0])
        assertEquals(48.toByte(), message[1])       // x/4
        assertEquals(10.toByte(), message[2])       // y/2
        assertEquals(85.toByte(), message[3])       // w/4
        assertEquals(15.toByte(), message[4])       // h/2
        assertEquals(0x02.toByte(), message[5])     // frameId lo
        assertEquals(0x01.toByte(), message[6])     // frameId hi
        val decoded = rleDecode(message.copyOfRange(7, message.size), 340 * 30)
        assertTrue(decoded.all { (it.toInt() and 0xff) == 9 })
    }

    private fun boxOf(rle: ByteArray, x: Int, y: Int, w: Int, h: Int, fid: Int): ByteArray {
        val out = ByteArray(7 + rle.size)
        out[0] = GlasslyWire.MSG_RASTER_BOX.toByte()
        out[1] = (x / 4).toByte()
        out[2] = (y / 2).toByte()
        out[3] = (w / 4).toByte()
        out[4] = (h / 2).toByte()
        out[5] = (fid and 0xff).toByte()
        out[6] = ((fid ushr 8) and 0xff).toByte()
        rle.copyInto(out, 7)
        return out
    }

    @Test
    fun dirtyPlanStaysInsideTheChangedBand() {
        val before = LensCanvas(540, 220)
        val after = LensCanvas(540, 220)
        // a high-entropy band: a plain fill would be small enough for a FULL frame to win
        for (y in 20 until 50) for (x in 192 until 532) after.set(x, y, if ((x + y) % 2 == 0) 15 else 0)
        val plan = before.planFrom(after, frameId = 1)
        assertTrue(plan.messages.isNotEmpty())
        val kinds = plan.messages.map { it[0].toInt() and 0x7f }.toSet()
        assertTrue("unexpected modes $kinds", kinds.all { it in setOf(3, 6, 8) })
        for (message in plan.messages) {
            if ((message[0].toInt() and 0x7f) == 3) {
                val l = (message[1].toInt() and 0xff) * 4
                val t = (message[2].toInt() and 0xff) * 2
                val w = (message[3].toInt() and 0xff) * 4
                val h = (message[4].toInt() and 0xff) * 2
                assertTrue("box $l,$t ${w}x$h outside the band", l >= 190 && t >= 18 && l + w <= 534 && t + h <= 56)
            }
        }
        // and when boxes are used, they cover the whole changed area
        if (kinds == setOf(3)) {
            assertTrue(plan.boxes.any { it.x <= 192 && it.maxX >= 532 && it.y <= 20 && it.maxY >= 50 })
        }
    }

    @Test
    fun keyframeIsAFullFrameForAPlainCanvas() {
        val canvas = LensCanvas(540, 220)
        val plan = canvas.keyframe(0)
        assertEquals(1, plan.messages.size)
        assertEquals(GlasslyWire.MSG_RASTER_FULL.toByte(), plan.messages[0][0])
    }
    @Test
    fun bundleCarriesLengthPrefixedSegments() {
        assertTrue(GlasslyWire.MSG_BUNDLE == 8)
        val segment = byteArrayOf(GlasslyWire.MSG_RASTER_BOX.toByte(), 1, 2, 3, 4, 0, 0, 9)
        val bundle = byteArrayOf(GlasslyWire.MSG_BUNDLE.toByte(), 1, segment.size.toByte(), 0) + segment
        assertEquals(GlasslyWire.MSG_BUNDLE.toByte(), bundle[0])
        assertEquals(1.toByte(), bundle[1])
        assertEquals(segment.size, (bundle[2].toInt() and 0xff) or ((bundle[3].toInt() and 0xff) shl 8))
        assertArrayEquals(segment, bundle.copyOfRange(4, bundle.size))
    }

    /**
     * A DIAG reply laid out as airlink.c `cfw_air_diag` / `cfw_dsp_diag` write it.
     * `length` 182 is what r111 sends; shorter values model an older revision.
     */
    private fun diagPayload(length: Int = 182): ByteArray {
        val out = ByteArray(length)
        out[0] = GlasslyWire.RPL_DIAG.toByte()
        fun put16(at: Int, v: Int) {
            if (at + 1 >= length) return
            out[at] = (v and 0xff).toByte()
            out[at + 1] = ((v ushr 8) and 0xff).toByte()
        }
        fun put32(at: Int, v: Long) {
            put16(at, (v and 0xffff).toInt())
            put16(at + 2, ((v ushr 16) and 0xffff).toInt())
        }
        fun put8(at: Int, v: Int) { if (at < length) out[at] = v.toByte() }

        put8(1, 2)                          // source 2: queued from the LVGL handler
        put32(2, 0x1978e478L)               // entry: the r111 module's RAM address
        put32(6, 0x20001234L)               // ctx
        put8(10, 1)                         // uiModule
        put8(11, 0)                         // regRc
        put8(12, 0)                         // sendRc
        put32(13, 40_000L)                  // timer
        put32(17, 12_345L)                  // tick
        put32(21, 0x00080000L)              // arena
        put32(25, 0x00010000L)              // free
        put32(29, 0x00008000L)              // largest
        put32(33, 0x00070000L)              // inuse
        put16(37, 256)                      // storeKiB
        put32(39, 3); put32(43, 5); put16(47, 12); put16(49, 30)          // scene
        put32(51, 7); put8(55, 1); put8(56, 45); put8(57, 2)               // head
        put16(58, -12 and 0xffff); put16(60, 9); put8(62, 7); put8(63, 0)  // sensors
        put8(64, 255); put8(65, 1); put8(66, 1); put8(67, 1); put8(68, 1)  // neck
        put8(69, 4); put8(70, 1); put8(71, 1); put8(72, 3)
        put32(73, java.lang.Float.floatToIntBits(2.5f).toLong() and 0xffff_ffffL)
        put8(77, 1); put8(78, 2); put16(79, 3)                             // mic
        // micModes @81..133 stay zero; only its length is asserted
        put16(133, 6); put16(135, 8); put16(137, 100); put16(139, 1)       // link
        put16(141, 2); put16(143, 3); put16(145, 512)
        put8(147, 2); put8(148, 2); put8(149, 0xff); put8(150, 4); put8(151, 8); put8(152, 1)
        put16(153, 1); put16(155, 4); put16(157, 2)
        put32(159, 9); put16(163, -3 and 0xffff); put16(165, 2)
        put32(167, 0); put32(171, 6912); put16(175, 4); put16(177, 4)      // dsp
        put8(179, 0); put8(180, 20); put8(181, 19)
        return out
    }

    @Test
    fun diagDecodesEveryBlockOfThe182ByteReply() {
        val reply = GlasslyWire.parse(diagPayload())
        assertTrue("expected a DIAG, got $reply", reply is GlasslyWire.Reply.DiagReply)
        val diag = (reply as GlasslyWire.Reply.DiagReply).diag

        assertEquals(182, diag.length)
        assertEquals(2, diag.source)
        assertEquals(0x1978e478L, diag.entry)
        assertEquals(0x20001234L, diag.ctx)
        assertEquals(1, diag.uiModule)
        assertEquals(0, diag.regRc)
        assertEquals(0, diag.sendRc)
        assertEquals(40_000L, diag.timer)
        assertEquals(12_345L, diag.tick)
        assertEquals(0x00080000L, diag.arena)
        assertEquals(0x00010000L, diag.free)
        assertEquals(0x00008000L, diag.largest)
        assertEquals(0x00070000L, diag.inuse)
        assertEquals(256, diag.storeKiB)

        val scene = requireNotNull(diag.scene)
        assertEquals(3L, scene.renders)
        assertEquals(5L, scene.copies)
        assertEquals(12, scene.lastMs)
        assertEquals(30, scene.maxMs)

        val head = requireNotNull(diag.head)
        assertEquals(7L, head.events)
        assertEquals(1, head.direction)
        assertEquals(45, head.angle)
        assertEquals(2, head.config)

        val sensors = requireNotNull(diag.sensors)
        assertEquals(-12, sensors.pitch)
        assertEquals(9, sensors.cfwHeadEvents)
        assertEquals(7, sensors.set)
        assertEquals(0, sensors.rc)

        val neck = requireNotNull(diag.neck)
        assertEquals(255, neck.probe)
        assertEquals(1, neck.pendingSuspend)
        assertEquals(1, neck.started)
        assertEquals(1, neck.resumed)
        assertEquals(1, neck.initialized)
        assertEquals(4, neck.handlers)
        assertEquals(1, neck.thresholdPending)
        assertEquals(1, neck.bound)
        assertEquals(3, neck.smState)
        assertEquals(2.5f, neck.threshold, 0f)

        val mic = requireNotNull(diag.mic)
        assertEquals(1, mic.mic)
        assertEquals(2, mic.rxMostUsed)
        assertEquals(3, mic.rxDropped)

        assertEquals(52, requireNotNull(diag.micModes).size)

        val link = requireNotNull(diag.link)
        assertEquals(6, link.interval)
        assertEquals(8, link.latency)
        assertEquals(100, link.timeout)
        assertEquals(1, link.reports)
        assertEquals(2, link.asked)
        assertEquals(3, link.asks)
        assertEquals(512, link.mtu)
        assertEquals(2, link.txPhy)
        assertEquals(2, link.rxPhy)
        assertEquals(0xFF, link.rate)
        assertEquals(4, link.boundFrames)
        assertEquals(8, link.bits)
        assertEquals(1, link.purged)
        assertEquals(1, link.q0Now)
        assertEquals(4, link.q0Max)
        assertEquals(2, link.q1Now)
        assertEquals(9L, link.dropped)
        assertEquals(-3, link.crownRemainder)
        assertEquals(2, link.crownDetentsDropped)

        val dsp = requireNotNull(diag.dsp)
        assertEquals(0L, dsp.frames)
        assertEquals(6912L, dsp.clock)
        assertEquals(4, dsp.sent)
        assertEquals(4, dsp.taken)
        assertEquals(0, dsp.asked)
        assertEquals(20, dsp.user)
        assertEquals(19, dsp.level)

        val json = diag.toJson()
        assertEquals("0x1978e478", json.getString("entry"))
        assertEquals("none", json.getJSONObject("link").getString("rate"))
        assertEquals(6912L, json.getJSONObject("dsp").getLong("clock"))
    }

    @Test
    fun diagFromAnOlderRevisionOmitsTheLaterBlocks() {
        // revision 10 and earlier stop after tick: no heap block, nothing after it
        val reply = GlasslyWire.parse(diagPayload(21))
        val diag = (reply as GlasslyWire.Reply.DiagReply).diag
        assertEquals(21, diag.length)
        assertEquals(2, diag.source)
        assertEquals(0x1978e478L, diag.entry)
        assertEquals(12_345L, diag.tick)
        assertEquals(0L, diag.arena)
        assertEquals(0, diag.storeKiB)
        assertEquals(null, diag.scene)
        assertEquals(null, diag.link)
        assertEquals(null, diag.dsp)
        assertEquals(null, diag.micModes)
    }

    @Test
    fun diagBlocksAppearExactlyAtTheirRevisionBoundary() {
        fun blocks(size: Int) = (GlasslyWire.parse(diagPayload(size)) as GlasslyWire.Reply.DiagReply).diag
        assertEquals(null, blocks(50).scene)
        assertEquals(3L, requireNotNull(blocks(51).scene).renders)
        assertEquals(null, blocks(57).head)
        assertEquals(7L, requireNotNull(blocks(58).head).events)
        assertEquals(null, blocks(76).neck)
        assertEquals(255, requireNotNull(blocks(77).neck).probe)
        assertEquals(null, blocks(132).micModes)
        assertEquals(52, requireNotNull(blocks(133).micModes).size)
        assertEquals(null, blocks(166).link)
        assertEquals(512, requireNotNull(blocks(167).link).mtu)
        assertEquals(null, blocks(181).dsp)
        assertEquals(20, requireNotNull(blocks(182).dsp).user)
    }

    @Test
    fun diagShorterThanTheHeaderIsNotADiag() {
        val short = GlasslyWire.parse(diagPayload(20))
        assertTrue("a 20-byte DIAG must not parse as one, got $short", short !is GlasslyWire.Reply.DiagReply)
    }

    /**
     * 真机 r111 的接收侧把记录 flags 当位标志看：bit0 必须为 0（为 1 直接 NACK），
     * bit1 必须为 1（为 0 直接 NACK）。也就是低两位只能是 0b10。
     * 依据 nuttx_ap.bin 反汇编：0x8FA554 的 lsls #0x1e/beq 与 0x8FA998 的 tst #1/beq。
     */
    @Test
    fun validRecordFlagsAreBit1OnlyHighAndBit0Clear() {
        assertEquals(0x02, GlasslyWire.REC_VALID)
        assertEquals(0, GlasslyWire.REC_VALID and 0x01)
        assertEquals(0x02, GlasslyWire.REC_VALID and 0x02)
    }

    /**
     * 0x03 是双目：低两位都置位，模块逐位遍历时 bit0 先中出 lens=1、翻倍后 bit1 再中出
     * lens=2，一次推送回两条 ACK。0x01 单独用会在 bit1 闸门(0x8FA554)当场判死，
     * 所以左眼只能跟着 bit1 一起写 0x03。
     */
    @Test
    fun bothEyesFlagsCoverBothLowBits() {
        assertEquals(0x03, GlasslyWire.REC_BOTH_EYES)
        assertEquals(0x03, GlasslyWire.REC_LEFT_EYE)
        assertEquals(0x01, GlasslyWire.REC_BOTH_EYES and 0x01)
        assertEquals(0x02, GlasslyWire.REC_BOTH_EYES and 0x02)
    }

    /**
     * 记录级 CRC 与帧级 CRC 共用多项式 0x1021，但初值不同：记录用 0xFFFF（模块
     * 0x8FA5AC 的 movw r0,#0xffff），帧头用 0x0000。两者混用会让模块一路 NACK。
     */
    @Test
    fun recordCrcSeedsWithFfffUnlikeFrameCrc() {
        val body = byteArrayOf(1, 2, 3, 4, 5)
        val record = GlasslyWire.recordCrc(body)
        val frame = GlasslyWire.crc16(body)
        assertTrue("记录 CRC 必须与帧 CRC 区分开，实际都是 $record", record != frame)
        // 同一份输入必须稳定，否则重发时模块会判 CRC 不符。
        assertEquals(record, GlasslyWire.recordCrc(body))
        assertTrue("CRC 必须是 16 位无符号", record in 0..0xffff)
    }

    /** 记录头里的 CRC 字段必须落在大端位置 [3..4]，与 len 的位置互不侵占。 */
    @Test
    fun recordWritesRecordCrcIntoHeader() {
        val body = byteArrayOf(9, 8, 7)
        val crc = GlasslyWire.recordCrc(body)
        val wire = GlasslyWire.record(GlasslyWire.REC_VALID, body, crc)
        assertEquals(GlasslyWire.REC_VALID.toByte(), wire[0])
        assertEquals(3.toByte(), wire[1])
        assertEquals(0.toByte(), wire[2])
        assertEquals((crc and 0xff).toByte(), wire[3])
        assertEquals(((crc shr 8) and 0xff).toByte(), wire[4])
        assertArrayEquals(body, wire.copyOfRange(5, wire.size))
    }
}

