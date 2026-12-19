package com.openrayneo.android.local.toolbox

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/**
 * 把自制工具钉到桌面（M6 ④）。
 *
 * 快捷方式 = 一条 `moss://tool/<id>` 深链 Intent + 该工具自己的字形图标，由系统 Launcher 托管：
 * - App 被删/工具被删时，系统自己把快捷方式置灰，不需要我们维护副本；
 * - 同名 id 重复钉，ShortcutManager 会覆盖同一条，不会堆一排。
 */
object ToolShortcuts {

    fun isSupported(context: Context): Boolean =
        ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** 这个工具是不是已经在桌面上了（系统侧 pinned 列表为准）。 */
    fun isPinned(context: Context, toolId: String): Boolean = runCatching {
        ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .any { it.id == shortcutId(toolId) }
    }.getOrDefault(false)

    /**
     * 返回是否成功发起「钉到桌面」请求（真正落桌面要用户在系统弹窗里点确定）。
     *
     * 注意：Launcher 把每次钉都存成独立条目，同一个 id 再钉一次会**多一个图标**而不是替换，
     * 且旧图标走 Launcher 自己的图标缓存（改字形后不会自动刷新）。所以调用方要先问
     * [isPinned]，已钉的直接提示用户「去桌面删旧的」，别重复钉。
     */
    fun pin(context: Context, toolId: String, label: String, glyph: String = "🧩"): Boolean {
        if (!isSupported(context)) return false
        if (isPinned(context, toolId)) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ToolDeepLink.build(toolId))).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId(toolId))
            .setShortLabel(label.take(10))
            .setLongLabel(label.take(30))
            .setIcon(glyphIcon(glyph))
            .setLongLived(true)
            .setIntent(intent)
            .build()
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut, null) }
            .getOrDefault(false)
    }

    private fun shortcutId(toolId: String) = "tool-$toolId"

    /**
     * 每个工具自己的图标：暖粉圆底 + 字形。桌面上一眼能分出「番茄钟 / 喝水 / 训练」，
     * 而不是一排一模一样的 App 图标。纯 Canvas 绘制，不需要额外资源。
     */
    private fun glyphIcon(glyph: String): IconCompat {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val radius = size / 2f
        // 外圈：深底（与 App 暗色地面一致）
        canvas.drawCircle(radius, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1A1214")
        })
        // 内圈：暖粉，跟莫奈主色同族
        canvas.drawCircle(radius, radius, radius - 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6AEC2")
        })
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2A1C21")
            textSize = size * 0.52f
            textAlign = Paint.Align.CENTER
        }
        val fm = text.fontMetrics
        canvas.drawText(glyph, radius, radius - (fm.ascent + fm.descent) / 2f, text)
        return IconCompat.createWithBitmap(bmp)
    }
}