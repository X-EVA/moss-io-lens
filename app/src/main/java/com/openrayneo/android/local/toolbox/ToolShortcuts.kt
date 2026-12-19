package com.openrayneo.android.local.toolbox

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/**
 * 把自制工具钉到桌面（M6 ④）。
 *
 * 快捷方式 = 一条 `moss://tool/<id>` 深链 Intent + 应用图标，由系统 Launcher 托管：
 * - App 被删/工具被删时，系统自己把快捷方式置灰，不需要我们维护副本；
 * - 同名 id 重复钉，ShortcutManager 会覆盖同一条，不会堆一排。
 */
object ToolShortcuts {

    fun isSupported(context: Context): Boolean =
        ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /** 返回是否成功发起「钉到桌面」请求（真正落桌面要用户在系统弹窗里点确定）。 */
    fun pin(context: Context, toolId: String, label: String): Boolean {
        if (!isSupported(context)) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(ToolDeepLink.build(toolId))).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val shortcut = ShortcutInfoCompat.Builder(context, "tool-$toolId")
            .setShortLabel(label.take(10))
            .setLongLabel(label.take(30))
            .setIcon(IconCompat.createWithResource(context, context.applicationInfo.icon))
            .setIntent(intent)
            .build()
        return runCatching { ShortcutManagerCompat.requestPinShortcut(context, shortcut, null) }
            .getOrDefault(false)
    }
}