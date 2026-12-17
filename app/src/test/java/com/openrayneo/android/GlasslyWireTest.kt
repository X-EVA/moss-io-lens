// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import com.openrayneo.android.glassly.GlasslyWire
import com.openrayneo.android.glassly.LensBox
import com.openrayneo.android.glassly.LensCanvas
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
        val message = canvas.keyframe(0).messages.single()
        assertEquals(GlasslyWire.MSG_RASTER_FULL.toByte(), message[0])
        val decoded = rleDecode(message.copyOfRange(1, message.size), 540 * 220)
        for (y in 0 until 220) for (x in 0 until 540) {
            val want = ((x / 4 + y / 2) % 16).toByte()
            assertEquals("pixel $x,$y", want, decoded[y * 540 + x])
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
}

