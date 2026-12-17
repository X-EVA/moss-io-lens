package com.openrayneo.android

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import org.json.JSONObject

/**
 * 通用音乐通道（MediaSession）。
 *
 * 网易云、QQ 音乐、Spotify、Apple Music、本地播放器都实现 MediaSession，
 * 读一次就全覆盖，不用逐家适配。**不需要** MEDIA_CONTENT_CONTROL 系统级权限——
 * `getActiveSessions(ComponentName)` 允许把「已启用的通知监听组件」当合法调用方。
 *
 * 关键教训（真机实测）：vivo 上 `getActiveSessions` 会阻塞到 30 秒级，
 * 所以它**绝不能出现在工具调用路径里**。这里改成：
 *   1. `start()` 在后台线程注册 OnActiveSessionsChangedListener，并把首次列表灌进缓存；
 *   2. `current()` / `control()` 只读 `CopyOnWriteArrayList` 里的 MediaController，
 *      metadata / playbackState 都是本地缓存副本，不产生 IPC。
 *
 * 拿不到的只有歌词文本——歌词不在 MediaSession 标准里，仍由 DSH watch 提供。
 */
object MediaTunes {

    // ComponentName 的包名必须是运行时的 applicationId（com.openrayneo.android.lens），
    // 不是源码命名空间（com.openrayneo.android）——写错会抛
    // "packageName does not belong to the calling uid"。用 ctx.packageName 自动取对。
    private fun listenerComponent(ctx: Context) =
        ComponentName(ctx.packageName, com.openrayneo.android.local.NotifyListener::class.java.name)

    private val sessions = java.util.concurrent.CopyOnWriteArrayList<MediaController>()

    @Volatile private var started = false
    @Volatile private var ready = false
    @Volatile private var lastError = "尚未初始化"

    /** 后台线程调用。返回诊断串；失败不抛异常。 */
    fun start(ctx: Context): String {
        if (started) return lastError
        started = true
        return runCatching {
            val msm = ctx.getSystemService(MediaSessionManager::class.java)
                ?: throw IllegalStateException("没有 MediaSessionManager")
            msm.addOnActiveSessionsChangedListener({ list ->
                sessions.clear()
                if (list != null) sessions.addAll(list)
                ready = true
            }, listenerComponent(ctx), android.os.Handler(android.os.Looper.getMainLooper()))
            // 不等回调，先同步灌一次（这一步慢，所以整体在后台线程）
            runCatching {
                val now = msm.getActiveSessions(listenerComponent(ctx))
                sessions.clear()
                sessions.addAll(now)
            }
            ready = true
            lastError = ""
            ""
        }.getOrElse {
            lastError = it.javaClass.simpleName + ":" + (it.message ?: "")
            lastError
        }
    }

    private fun pick(): MediaController? {
        // 正在播放优先；否则取任何带标题的（暂停中也要能读到"上一首是什么"）
        return sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: sessions.firstOrNull { !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() }
    }

    /** 读当前曲目；没有会话或缺标题返回 null。纯内存操作。 */
    fun current(): JSONObject? {
        val c = pick() ?: return null
        val md = c.metadata ?: return null
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        if (title.isBlank()) return null
        val ps = c.playbackState
        return JSONObject()
            .put("app", c.packageName)
            .put("title", title)
            .put("artist", md.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty())
            .put("album", md.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
            .put("durationMs", md.getLong(MediaMetadata.METADATA_KEY_DURATION))
            .put("positionMs", ps?.position ?: 0L)
            .put("playing", ps?.state == PlaybackState.STATE_PLAYING)
    }

    /** play / pause / toggle / next / prev。放后台线程调。 */
    fun control(ctx: Context, action: String): JSONObject {
        val c = pick() ?: throw IllegalStateException(
            "没有可控制的媒体会话（" + if (ready) "当前没有播放器在放" else "媒体监听未就绪：$lastError" + "）"
        )
        val tc = c.transportControls ?: throw IllegalStateException("该播放器不支持远程控制")
        val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING
        when (action.trim().lowercase()) {
            "play" -> tc.play()
            "pause" -> tc.pause()
            "toggle" -> if (playing) tc.pause() else tc.play()
            "next" -> tc.skipToNext()
            "prev", "previous" -> tc.skipToPrevious()
            else -> throw IllegalArgumentException("不支持的动作：$action（可用 play/pause/toggle/next/prev）")
        }
        return JSONObject().put("ok", true).put("action", action).put("app", c.packageName)
            .put("wasPlaying", playing)
    }

    /** 诊断用：会话数、是否就绪、上次错误。 */
    fun status(): JSONObject = JSONObject()
        .put("ready", ready)
        .put("sessions", sessions.size)
        .put("packages", sessions.joinToString(",") { it.packageName })
        .put("error", lastError)
}