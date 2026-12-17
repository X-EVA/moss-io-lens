package com.openrayneo.android.local

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * 镜屏排版与绘制：540×220 单页。
 *
 * 为什么单独一层：仲裁器（DisplayArbiter）只回答"谁该显示"，不回答"长什么样"。
 * 分开之后，同一帧可以在不接眼镜的情况下渲染成 PNG 来验版式——这是模拟器阶段唯一能验镜屏的方法。
 *
 * 版式约束（用户定的）：
 * 1. 导航在场：主区只放「转向图标 + 距离 + 路名」，不放歌词；
 * 2. 导航不在场、只在放歌：歌词压成一行挂在下缘（通知栏高度）；
 * 3. 麦克风在听或助手在播报：歌词让位，主区留空只留一个聆听提示。
 */
object HudPainter {

    const val W = 540
    const val H = 220

    private const val NAV_TOP = 0
    private const val TICKER_TOP = 168

    data class Nav(val action: String, val distText: String, val road: String)

    data class Spec(
        val nav: Nav? = null,
        val lyricCur: String = "",
        val lyricNext: String = "",
        val voice: Boolean = false,
        val ticker: String? = null,
    )

    fun render(spec: Spec): Bitmap {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)

        val nav = spec.nav
        when {
            spec.voice -> drawVoice(c)
            nav != null -> {
                drawTurnIcon(c, nav.action)
                drawDistance(c, nav.distText)
                drawRoad(c, nav.road)
            }
            else -> drawLyrics(c, spec.lyricCur, spec.lyricNext)
        }

        // 通知条：无论主区是什么，都压在最下层，单行滚动由上半段循环喂文本。
        spec.ticker?.takeIf { it.isNotBlank() }?.let { drawTicker(c, it) }
        return bmp
    }

    // ------------------------------------------------------------ 主区

    private fun drawTurnIcon(c: Canvas, action: String) {
        val a = action.lowercase()
        val p = Path()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 15f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
        val head = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        val cx = 78f
        when {
            a.contains("掉头") || a.contains("uturn") || a.contains("u-turn") -> {
                // 掉头：右侧上行 → 顶部半圆 → 左侧下行，箭头朝下
                p.moveTo(cx + 16f, 130f)
                p.lineTo(cx + 16f, 86f)
                p.quadTo(cx + 16f, 60f, cx, 60f)
                p.quadTo(cx - 16f, 60f, cx - 16f, 86f)
                p.lineTo(cx - 16f, 112f)
                c.drawPath(p, stroke)
                triangle(c, head, cx - 16f, 134f, 24f, down = true)
            }
            a.contains("左") || a.contains("left") -> {
                p.moveTo(cx + 6f, 132f)
                p.lineTo(cx + 6f, 88f)
                p.quadTo(cx + 6f, 66f, cx - 16f, 66f)
                p.lineTo(cx - 30f, 66f)
                c.drawPath(p, stroke)
                triangle(c, head, cx - 46f, 66f, 26f, left = true)
            }
            a.contains("右") || a.contains("right") -> {
                p.moveTo(cx - 6f, 132f)
                p.lineTo(cx - 6f, 88f)
                p.quadTo(cx - 6f, 66f, cx + 16f, 66f)
                p.lineTo(cx + 30f, 66f)
                c.drawPath(p, stroke)
                triangle(c, head, cx + 46f, 66f, 26f, right = true)
            }
            a.contains("到达") || a.contains("arrive") -> {
                c.drawCircle(cx, 84f, 26f, stroke)
                c.drawCircle(cx, 84f, 10f, head)
            }
            else -> {
                // 直行
                p.moveTo(cx, 132f)
                p.lineTo(cx, 62f)
                c.drawPath(p, stroke)
                triangle(c, head, cx, 46f, 26f)
            }
        }
    }

    private fun triangle(c: Canvas, p: Paint, x: Float, y: Float, s: Float, up: Boolean = false, left: Boolean = false, right: Boolean = false, down: Boolean = false) {
        val path = Path()
        when {
            left -> { path.moveTo(x, y); path.lineTo(x + s, y - s * 0.8f); path.lineTo(x + s, y + s * 0.8f) }
            down -> { path.moveTo(x, y); path.lineTo(x - s * 0.8f, y - s); path.lineTo(x + s * 0.8f, y - s) }
            right -> { path.moveTo(x, y); path.lineTo(x - s, y - s * 0.8f); path.lineTo(x - s, y + s * 0.8f) }
            else -> { path.moveTo(x, y); path.lineTo(x - s * 0.8f, y + s); path.lineTo(x + s * 0.8f, y + s) }
        }
        path.close()
        c.drawPath(path, p)
    }

    private fun drawDistance(c: Canvas, text: String) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 70f
        }
        c.drawText(text.ifBlank { "--" }, 150f, 112f, p)
    }

    private fun drawRoad(c: Canvas, road: String) {
        if (road.isBlank()) return
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B4B8BC")
            textSize = 27f
        }
        c.drawText(ellipsize(road, p, W - 170f), 152f, 152f, p)
    }

    private fun drawVoice(c: Canvas) {
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#37C871") }
        c.drawCircle(70f, 96f, 16f, dot)
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor("#37C871")
        }
        c.drawCircle(70f, 96f, 28f, ring)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6E8EA")
            textSize = 34f
        }
        c.drawText("正在聆听", 116f, 108f, p)
    }

    private fun drawLyrics(c: Canvas, cur: String, next: String) {
        if (cur.isBlank() && next.isBlank()) return
        val p1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        c.drawText(ellipsize(cur, p1, W - 48f), 24f, 92f, p1)
        if (next.isNotBlank()) {
            val p2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#8A9096")
                textSize = 28f
            }
            c.drawText(ellipsize(next, p2, W - 48f), 24f, 136f, p2)
        }
    }

    private fun drawTicker(c: Canvas, text: String) {
        val band = Paint().apply { color = Color.parseColor("#12161A") }
        c.drawRect(0f, TICKER_TOP.toFloat(), W.toFloat(), H.toFloat(), band)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E252B")
            strokeWidth = 2f
        }
        c.drawLine(0f, TICKER_TOP.toFloat(), W.toFloat(), TICKER_TOP.toFloat(), line)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DDE2E6")
            textSize = 26f
        }
        c.drawText(ellipsize(text, p, W - 32f), 16f, TICKER_TOP + 36f, p)
    }

    // ------------------------------------------------------------ 工具

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var s = text
        while (s.length > 1 && paint.measureText(s + "…") > maxWidth) s = s.dropLast(1)
        return s + "…"
    }
}