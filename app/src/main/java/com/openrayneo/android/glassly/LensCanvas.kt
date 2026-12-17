// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android.glassly

/** A rectangle on the lens canvas. RASTER_BOX granularity: left/width multiple of 4, top/height of 2. */
internal data class LensBox(val x: Int, val y: Int, val width: Int, val height: Int) {
    val maxX get() = x + width
    val maxY get() = y + height
    val area get() = width * height
    val isEmpty get() = width <= 0 || height <= 0

    fun union(other: LensBox): LensBox {
        val x0 = minOf(x, other.x)
        val y0 = minOf(y, other.y)
        return LensBox(x0, y0, maxOf(maxX, other.maxX) - x0, maxOf(maxY, other.maxY) - y0)
    }

    fun intersects(other: LensBox) =
        x < other.maxX && other.x < maxX && y < other.maxY && other.y < maxY
}

/**
 * One lens image: 540x220, one nibble (0…15 gray) per pixel. The CFW expands v to v*17,
 * so 0 is black and 15 is white.
 */
internal class LensCanvas(
    val width: Int = WIDTH,
    val height: Int = HEIGHT,
    val pixels: ByteArray = ByteArray(width * height),
) {
    companion object {
        const val WIDTH = 540
        const val HEIGHT = 220
        /** Rows 216-219 can fall outside the optics; keep content above this. */
        const val SAFE_BOTTOM = 215

        fun same(a: LensCanvas, b: LensCanvas) = a.pixels.contentEquals(b.pixels)
    }

    val bounds get() = LensBox(0, 0, width, height)

    operator fun get(x: Int, y: Int): Int = pixels[y * width + x].toInt() and 0x0f

    operator fun set(x: Int, y: Int, value: Int) {
        if (x in 0 until width && y in 0 until height) pixels[y * width + x] = (value and 0x0f).toByte()
    }

    fun copy(): LensCanvas = LensCanvas(width, height, pixels.copyOf())

    /** 4-bit gray run-length code, whole canvas. */
    fun encode(): ByteArray = RleEncoder().also { enc ->
        for (p in pixels) enc.add(p.toInt() and 0x0f)
    }.finish()

    /** Same, restricted to [box]; rows of the box, left to right. */
    fun encode(box: LensBox): ByteArray {
        val enc = RleEncoder()
        for (y in box.y until box.maxY) {
            val row = y * width
            for (x in box.x until box.maxX) enc.add(pixels[row + x].toInt() and 0x0f)
        }
        return enc.finish()
    }

    /** RASTER_FULL / RASTER_BOX / BUNDLE messages that bring the glasses from [old] to this canvas. */
    fun planFrom(old: LensCanvas?, frameId: Int, maxBoxes: Int = 12): RasterPlan {
        if (old == null || old.width != width || old.height != height) return keyframe(frameId)
        val boxes = dirtyBoxes(old, this, maxBoxes)
        if (boxes.isEmpty()) return RasterPlan(emptyList(), keyframe = false, boxes = emptyList())
        val segments = ArrayList<Segment>()
        for (box in boxes) segments += boxSegments(box, frameId)
        val packed = pack(segments)
        val full = rasterFull()
        if (full.size <= GlasslyWire.MAX_MESSAGE && full.size <= packed.sumOf { it.size }) {
            return RasterPlan(listOf(full), keyframe = true, boxes = listOf(bounds))
        }
        return RasterPlan(packed, keyframe = false, boxes = segments.map { it.box })
    }

    fun keyframe(frameId: Int): RasterPlan {
        val full = rasterFull()
        if (full.size <= GlasslyWire.MAX_MESSAGE) return RasterPlan(listOf(full), keyframe = true, boxes = listOf(bounds))
        val segments = boxSegments(bounds, frameId)
        return RasterPlan(pack(segments), keyframe = true, boxes = segments.map { it.box })
    }

    private fun rasterFull(): ByteArray {
        val rle = encode()
        val out = ByteArray(1 + rle.size)
        out[0] = GlasslyWire.MSG_RASTER_FULL.toByte()
        rle.copyInto(out, 1)
        return out
    }

    private fun rasterBox(box: LensBox, frameId: Int): ByteArray {
        val rle = encode(box)
        val out = ByteArray(7 + rle.size)
        out[0] = GlasslyWire.MSG_RASTER_BOX.toByte()
        out[1] = (box.x / 4).toByte()
        out[2] = (box.y / 2).toByte()
        out[3] = (box.width / 4).toByte()
        out[4] = (box.height / 2).toByte()
        out[5] = (frameId and 0xff).toByte()
        out[6] = ((frameId ushr 8) and 0xff).toByte()
        rle.copyInto(out, 7)
        return out
    }

    private data class Segment(val box: LensBox, val message: ByteArray)

    private fun boxSegments(box: LensBox, frameId: Int): List<Segment> {
        val message = rasterBox(box, frameId)
        if (message.size + 4 <= GlasslyWire.MAX_MESSAGE || box.height <= 2) return listOf(Segment(box, message))
        val top = ((box.height / 2 + 1) / 2) * 2
        val upper = LensBox(box.x, box.y, box.width, top)
        val lower = LensBox(box.x, box.y + top, box.width, box.height - top)
        return boxSegments(upper, frameId) + boxSegments(lower, frameId)
    }

    private fun pack(segments: List<Segment>): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var group = ArrayList<ByteArray>()
        var size = 2
        fun close() {
            when {
                group.size == 1 -> out += group[0]
                group.isNotEmpty() -> {
                    val body = ByteArrayOutputStream2()
                    body.byte(GlasslyWire.MSG_BUNDLE)
                    body.byte(group.size)
                    for (m in group) {
                        body.byte(m.size and 0xff)
                        body.byte((m.size ushr 8) and 0xff)
                        body.bytes(m)
                    }
                    out += body.toByteArray()
                }
            }
            group = ArrayList()
            size = 2
        }
        for (segment in segments) {
            if (group.isNotEmpty() && (size + 2 + segment.message.size > GlasslyWire.MAX_MESSAGE || group.size == 255)) close()
            group += segment.message
            size += 2 + segment.message.size
        }
        close()
        return out
    }

    /**
     * Cell-based diff (4x2 cells) → aligned, disjoint boxes that cover every changed pixel.
     * Port of the reference client's LensDiff.dirtyBoxes.
     */
    private fun dirtyBoxes(old: LensCanvas, new: LensCanvas, maxBoxes: Int, mergeSlack: Int = 512): List<LensBox> {
        val cw = 4
        val ch = 2
        val cols = (new.width + cw - 1) / cw
        val rows = (new.height + ch - 1) / ch
        val dirty = BooleanArray(cols * rows)
        var any = false
        for (y in 0 until new.height) {
            val row = y * new.width
            val cellRow = (y / ch) * cols
            var x = 0
            while (x < new.width) {
                if (old.pixels[row + x] != new.pixels[row + x]) {
                    dirty[cellRow + x / cw] = true
                    any = true
                    x = (x / cw + 1) * cw
                } else x++
            }
        }
        if (!any) return emptyList()

        data class Rect(var c0: Int, var c1: Int, var r0: Int, var r1: Int) {
            val area get() = (c1 - c0) * (r1 - r0)
        }

        var open = ArrayList<Rect>()
        val closed = ArrayList<Rect>()
        for (r in 0 until rows) {
            val runs = ArrayList<IntArray>()
            var c = 0
            while (c < cols) {
                if (!dirty[r * cols + c]) { c++; continue }
                var end = c + 1
                while (end < cols && dirty[r * cols + end]) end++
                val last = runs.lastOrNull()
                if (last != null && c - last[1] <= 2) last[1] = end else runs += intArrayOf(c, end)
                c = end
            }
            val next = ArrayList<Rect>()
            for (run in runs) {
                var rect = Rect(run[0], run[1], r, r + 1)
                val remaining = ArrayList<Rect>()
                for (o in open) {
                    if (o.c0 <= rect.c1 && rect.c0 <= o.c1) {
                        rect = Rect(minOf(o.c0, rect.c0), maxOf(o.c1, rect.c1), minOf(o.r0, rect.r0), r + 1)
                    } else remaining += o
                }
                open = remaining
                val touch = next.indexOfFirst { it.c0 <= rect.c1 && rect.c0 <= it.c1 }
                if (touch >= 0) {
                    val n = next.removeAt(touch)
                    rect = Rect(minOf(n.c0, rect.c0), maxOf(n.c1, rect.c1), minOf(n.r0, rect.r0), r + 1)
                }
                next += rect
            }
            closed += open
            open = next
        }
        closed += open

        var boxes = closed.map { LensBox(it.c0 * cw, it.r0 * ch, (it.c1 - it.c0) * cw, (it.r1 - it.r0) * ch) }
            .toMutableList()
        if (boxes.size > 256) {
            var all = boxes[0]
            for (b in boxes.drop(1)) all = all.union(b)
            return listOf(clip(all))
        }
        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in boxes.indices) {
                for (j in i + 1 until boxes.size) {
                    val u = boxes[i].union(boxes[j])
                    if (boxes[i].intersects(boxes[j]) || u.area - boxes[i].area - boxes[j].area <= mergeSlack) {
                        boxes[i] = u
                        boxes.removeAt(j)
                        merged = true
                        break@outer
                    }
                }
            }
        }
        val cap = maxOf(1, maxBoxes)
        while (boxes.size > cap) {
            var bi = 0
            var bj = 1
            var cost = Int.MAX_VALUE
            for (i in boxes.indices) for (j in i + 1 until boxes.size) {
                val c = boxes[i].union(boxes[j]).area - boxes[i].area - boxes[j].area
                if (c < cost) { cost = c; bi = i; bj = j }
            }
            boxes[bi] = boxes[bi].union(boxes[bj])
            boxes.removeAt(bj)
            var k = 0
            while (k < boxes.size) {
                if (k != bi && boxes[k].intersects(boxes[bi])) {
                    boxes[bi] = boxes[bi].union(boxes[k])
                    boxes.removeAt(k)
                    if (k < bi) bi--
                    k = 0
                } else k++
            }
        }
        return boxes.map { clip(it) }.sortedWith(compareBy({ it.y }, { it.x }))
    }

    private fun clip(box: LensBox) =
        LensBox(box.x, box.y, minOf(box.maxX, width) - box.x, minOf(box.maxY, height) - box.y)
}

internal data class RasterPlan(val messages: List<ByteArray>, val keyframe: Boolean, val boxes: List<LensBox>) {
    val byteCount get() = messages.sumOf { it.size }
}

/** The CFW's run-length code: `[cnt<<4|c]` for 1…15, `[c][cnt]` for 1…255, `[c][00][cnt u16]` beyond. */
internal class RleEncoder {
    private val out = ByteArrayOutputStream2()
    private var color = 0
    private var run = 0

    fun add(value: Int) {
        val v = value and 0x0f
        if (run > 0 && v == color && run < 0xffff) { run++; return }
        flush()
        color = v
        run = 1
    }

    private fun flush() {
        if (run <= 0) return
        when {
            run <= 15 -> out.byte((run shl 4) or color)
            run <= 255 -> { out.byte(color); out.byte(run) }
            else -> { out.byte(color); out.byte(0); out.byte(run and 0xff); out.byte((run ushr 8) and 0xff) }
        }
        run = 0
    }

    fun finish(): ByteArray { flush(); return out.toByteArray() }
}

internal class ByteArrayOutputStream2 {
    private var buffer = ByteArray(64)
    private var size = 0

    fun byte(value: Int) {
        if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        buffer[size++] = value.toByte()
    }

    fun bytes(values: ByteArray) {
        while (size + values.size > buffer.size) buffer = buffer.copyOf(buffer.size * 2)
        values.copyInto(buffer, size)
        size += values.size
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}