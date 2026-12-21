// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONObject

/**
 * The 0x06 application channel.
 *
 * The glasses open a connection by announcing what they carry —
 *
 * ```
 * {"type":3,"capabilities":[{"small.launcher.main":"1.0.2.0"}, … ]}
 * ```
 *
 * — and then send `{"type":1}` up to six times, apparently waiting for an answer. This App used
 * to drop both frames, which is why every mini-program on the device stayed unhandshaked: the
 * launcher, the weather widget, the subtitle segmenter and the assistant never got a peer.
 *
 * [answering] is kept switchable because the reply format is inferred, not documented: the only
 * honest way to learn it is to answer on a real pair and watch whether the `type=1` retries stop.
 */
internal class GlassesApps(
    private val send: (ByteArray, (Result<Unit>) -> Unit) -> Unit,
    private val log: (String) -> Unit,
    private val changed: () -> Unit,
) {
    data class App(val id: String, val version: String)

    companion object {
        /** How many `type=1` frames in a row the glasses send before they give up. */
        const val RETRIES_PER_CONNECTION = 6
    }

    @Volatile var apps: List<App> = emptyList(); private set
    @Volatile var announcedAt = 0L; private set
    @Volatile var requestsSeen = 0; private set
    @Volatile var acksSent = 0; private set
    @Volatile var lastReplyOk: Boolean? = null; private set

    /** Answer `type=1` with an AppList push. Off by default so the switch is a deliberate act. */
    @Volatile var answering = false

    /**
     * 固件的 AppListSyncController 打的是这两行：
     *   `AppListSync: request peer_version=%d connected=%d reply_sent=%d`
     *   `AppListSync: push accepted connected=%d peer_version=%d local_version=%d peer_apps=%u displayed_apps=%u`
     * 也就是说 `{"type":1}` 是它在要 AppList，回一个空的 `{"type":2}` 既没有 `sync_apps`
     * 也没有 `version`，第一关就过不去。这里按它读的字段名组装。
     */
    @Volatile var appsVersion = 1

    /** True once the glasses have told us what they carry, on any connection. */
    val announced get() = apps.isNotEmpty()

    /** Short line for the UI: the seven ids are long, the count and the launcher version suffice. */
    fun summary(): String {
        if (apps.isEmpty()) return "尚未上报"
        val launcher = apps.firstOrNull { it.id.endsWith(".launcher.main") }?.version
        return buildString {
            append("${apps.size} 个内置程序")
            if (!launcher.isNullOrBlank()) append(" · 桌面 $launcher")
        }
    }

    /** A phone link change: the ids are the glasses', not this connection's, keep them. */
    fun disconnected() {
        requestsSeen = 0
        lastReplyOk = null
        changed()
    }

    fun receive(payload: ByteArray) {
        val text = runCatching { String(payload, Charsets.UTF_8) }.getOrNull() ?: return
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (json.optInt("type", -1)) {
            3 -> {
                val list = json.optJSONArray("capabilities")
                val parsed = buildList {
                    if (list != null) for (i in 0 until list.length()) {
                        val entry = list.optJSONObject(i) ?: continue
                        entry.keys().forEach { id -> add(App(id, entry.optString(id))) }
                    }
                }
                apps = parsed
                announcedAt = System.currentTimeMillis()
                log("眼镜内置程序 ${parsed.size} 个：" + parsed.joinToString("、") { "${it.id} ${it.version}" })
                changed()
            }
            1 -> {
                requestsSeen++
                if (!answering) {
                    log("应用通道请求 #${requestsSeen}（type=1，当前不应答）")
                    changed()
                    return
                }
                val reply = appListPush()
                send(reply.toByteArray(Charsets.UTF_8)) { result ->
                    lastReplyOk = result.isSuccess
                    if (result.isSuccess) acksSent++
                    log(
                        "应用通道应答 #${requestsSeen}：" +
                            result.fold({ "已发送 $reply" }, { "失败 ${it.message ?: it.javaClass.simpleName}" }),
                    )
                    changed()
                }
                changed()
            }
            else -> log("应用通道未知帧 type=${json.optInt("type", -1)} len=${payload.size}")
        }
    }

    /**
     * AppList push：把眼镜先前上报的 7 个程序原样回给它，附上 version 与 peer_version。
     * 字段名取自固件日志里的 `sync_apps` / `peer_version` / `local_version`。
     */
    private fun appListPush(): String {
        val entries = apps.joinToString(",") { """{"id":"${it.id}","version":"${it.version}"}""" }
        return """{"type":2,"cmd":"sync_apps","version":$appsVersion,""" +
            """"peer_version":$appsVersion,"sync_apps":[$entries]}"""
    }
}
