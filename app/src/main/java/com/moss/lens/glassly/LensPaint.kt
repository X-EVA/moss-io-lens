// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens.glassly

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/** Everything the lens page shows, in one immutable snapshot. */
internal data class LensContent(
    val showNav: Boolean = true,
    val showLyrics: Boolean = true,
    val navAction: String = "",
    val navMeters: Int = -1,
    val navRoad: String = "",
    val lyricCur: String = "",
    val lyricTr: String = "",
    val lyricNext: String = "",
    val song: String = "",
    val artist: String = "",
    val assistant: String = "",
    val status: String = "",
) {
    /**
     * What changes on the lens; identical signatures skip the repaint entirely.
     *
     * [status] is deliberately left out: it flips between「镜屏待机」and「等待 3081 插件」whenever
     * the plugin answers or does not, and a signature that carries it repainted the whole page on
     * that flip — the lens blinked even though nothing the user reads had changed.
     */
    val signature: String
        get() = listOf(showNav, showLyrics, navAction, navMeters, navRoad, lyricCur, lyricTr, lyricNext,
            song, artist, assistant).joinToString("\u0001")
}

/**
 * Draws [LensContent] onto the 540x220 4-bit canvas: navigation on top, lyrics (or the
 * assistant's answer) underneath. One canvas per content, so a diff against the previous
 * frame only ships the boxes that changed — that is what keeps the page from flickering.
 */
internal class LensPainter {
    private val bitmap = Bitmap.createBitmap(LensCanvas.WIDTH, LensCanvas.HEIGHT, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        color = Color.WHITE
    }
    private val bold = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        color = Color.WHITE
    }
    private val glyphs = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 11f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val path = Path()

    fun draw(content: LensContent): LensCanvas {
        canvas.drawColor(Color.BLACK)
        val navOn = content.showNav && content.navAction.isNotBlank()
        val textZone = if (navOn) 118 else 0
        if (navOn) drawNavigation(content)
        drawBody(content, textZone)
        return quantize()
    }

    // ---- navigation ---------------------------------------------------------

    private fun drawNavigation(content: LensContent) {
        val box = RectF(14f, 6f, 106f, 98f)
        drawArrow(box, content.navAction)
        var x = 124f
        val distance = if (content.navMeters >= 0) distanceText(content.navMeters) else ""
        if (distance.isNotEmpty()) {
            bold.textSize = 56f
            val w = bold.measureText(distance)
            canvas.drawText(distance, x, 62f, bold)
            x += w + 10f
        }
        bold.textSize = 30f
        canvas.drawText(content.navAction, x, distance.isEmpty().let { if (it) 58f else 58f }, bold)
        paint.textSize = 24f
        paint.color = Color.rgb(170, 170, 170)
        val road = content.navRoad.ifBlank { content.status }
        if (road.isNotBlank()) canvas.drawText(ellipsize(road, paint, 540f - 124f), 124f, 100f, paint)
        paint.color = Color.WHITE
        // hairline under the navigation band
        fill.color = Color.rgb(70, 70, 70)
        canvas.drawRect(0f, 112f, 540f, 114f, fill)
        fill.color = Color.WHITE
    }

    private fun drawArrow(box: RectF, action: String) {
        val angle = when {
            action.contains("掉头") -> 180f
            action.contains("环岛") -> 0f
            action.contains("微左") || action.contains("稍左") || action.contains("偏左") -> -45f
            action.contains("微右") || action.contains("稍右") || action.contains("偏右") -> 45f
            action.contains("左") -> -90f
            action.contains("右") -> 90f
            else -> 0f
        }
        val cx = box.centerX()
        val cy = box.centerY()
        val size = minOf(box.width(), box.height())
        canvas.save()
        canvas.rotate(angle, cx, cy)
        val half = size / 2f - 8f
        path.reset()
        // shaft
        path.moveTo(cx, cy + half)
        path.lineTo(cx, cy - half + size * 0.18f)
        // head
        path.moveTo(cx - size * 0.26f, cy - half + size * 0.34f)
        path.lineTo(cx, cy - half)
        path.lineTo(cx + size * 0.26f, cy - half + size * 0.34f)
        canvas.drawPath(path, glyphs)
        canvas.restore()
        if (action.contains("到达") || action.contains("终点")) {
            glyphs.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, size * 0.22f, glyphs)
            glyphs.style = Paint.Style.STROKE
        }
    }

    private fun distanceText(meters: Int): String = when {
        meters < 0 -> ""
        meters >= 1000 -> String.format("%.1f", meters / 1000f).trimEnd('0').trimEnd('.') + " 公里"
        meters >= 100 -> "${meters / 10 * 10} 米"
        else -> "$meters 米"
    }

    // ---- lyrics / answer ----------------------------------------------------

    private fun drawBody(content: LensContent, top: Int) {
        val answer = content.assistant.trim()
        val lines = ArrayList<Pair<String, Float>>()
        if (answer.isNotEmpty()) {
            wrap(answer, 26f, 540f - 32f, 3).forEach { lines += it to 26f }
        } else if (content.showLyrics) {
            if (content.lyricCur.isNotBlank()) lines += content.lyricCur to 36f
            if (content.lyricTr.isNotBlank() && content.lyricTr != content.lyricCur) lines += content.lyricTr to 22f
            if (content.lyricNext.isNotBlank()) lines += content.lyricNext to 22f
        }
        if (lines.isEmpty()) {
            val idle = when {
                content.song.isNotBlank() -> content.song + if (content.artist.isNotBlank()) " · ${content.artist}" else ""
                else -> content.status.ifBlank { "镜屏待机" }
            }
            paint.textSize = 26f
            paint.color = Color.rgb(150, 150, 150)
            canvas.drawText(ellipsize(idle, paint, 508f), 16f, (LensCanvas.HEIGHT + top) / 2f + 10f, paint)
            paint.color = Color.WHITE
            return
        }
        var y = top + 34f
        lines.forEachIndexed { index, (text, size) ->
            val isCurrent = index == 0 && answer.isEmpty()
            paint.color = when {
                isCurrent -> Color.WHITE
                index == 0 -> Color.WHITE
                index == 1 && answer.isEmpty() && content.lyricTr.isNotBlank() -> Color.rgb(160, 160, 160)
                else -> Color.rgb(120, 120, 120)
            }
            if (isCurrent) {
                bold.textSize = size
                canvas.drawText(ellipsize(text, bold, 508f), 16f, y, bold)
            } else {
                paint.textSize = size
                canvas.drawText(ellipsize(text, paint, 508f), 16f, y, paint)
            }
            y += size * 1.32f
            if (y > LensCanvas.SAFE_BOTTOM) return
        }
        paint.color = Color.WHITE
    }

    private fun wrap(text: String, size: Float, maxWidth: Float, maxLines: Int): List<String> {
        paint.textSize = size
        val out = ArrayList<String>()
        var rest = text.replace('\n', ' ')
        while (rest.isNotEmpty() && out.size < maxLines) {
            var cut = paint.breakText(rest, true, maxWidth, null)
            if (cut <= 0) break
            if (cut < rest.length) {
                val space = rest.lastIndexOf(' ', cut)
                if (space > cut / 2) cut = space
            }
            out += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty() && out.isNotEmpty()) {
            out[out.size - 1] = ellipsize(out.last() + "…", paint, maxWidth)
        }
        return out
    }

    private fun ellipsize(text: String, p: Paint, maxWidth: Float): String {
        if (p.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && p.measureText(text, 0, end) > maxWidth - p.measureText("…")) end--
        return text.substring(0, end) + "…"
    }

    // ---- 8-bit bitmap → 4-bit canvas ---------------------------------------

    private fun quantize(): LensCanvas {
        val w = LensCanvas.WIDTH
        val h = LensCanvas.HEIGHT
        val argb = IntArray(w * h)
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)
        val pixels = ByteArray(w * h)
        for (i in argb.indices) {
            val c = argb[i]
            val r = (c ushr 16) and 0xff
            val g = (c ushr 8) and 0xff
            val b = c and 0xff
            val gray = (r * 77 + g * 150 + b * 29) shr 8
            pixels[i] = (((gray * 15 + 127) / 255)).toByte()
        }
        return LensCanvas(w, h, pixels)
    }

    /** The same canvas as an ARGB bitmap (v*17), for the phone-side preview. */
    fun preview(canvasIn: LensCanvas): Bitmap {
        val w = canvasIn.width
        val h = canvasIn.height
        val argb = IntArray(w * h)
        for (i in argb.indices) {
            val v = (canvasIn.pixels[i].toInt() and 0x0f) * 17
            argb[i] = (0xff shl 24) or (v shl 16) or (v shl 8) or v
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }
}