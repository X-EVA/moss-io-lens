// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 0x06 channel used to be dropped entirely, which left every on-board mini-program
 * unhandshaked. These cases pin the two frames that matter and the switch that answers them.
 */
class GlassesAppsTest {

    private class Recorder {
        val sent = mutableListOf<String>()
        fun bridge(answering: Boolean) = GlassesApps(
            send = { body, done -> sent += String(body, Charsets.UTF_8); done(Result.success(Unit)) },
            log = {},
            changed = {},
        ).apply { this.answering = answering }
    }

    private val announced = """
        {"type":3,"capabilities":[
          {"small.aisubtitle.segment":"1.4.0.0"},
          {"small.assistant.main":"1.0.0.0"},
          {"small.conversationassist.main":"1.0.0.1"},
          {"small.launcher.main":"1.0.2.0"},
          {"small.navigation.main":"1.0.0.2"},
          {"small.recall.main":"1.0.0.0"},
          {"small.workpal.main":"1.0.0.0"}]}
    """.trimIndent()

    @Test
    fun `capability announcement is kept as seven apps`() {
        val bridge = Recorder().bridge(false)
        bridge.receive(announced.toByteArray())

        assertEquals(7, bridge.apps.size)
        assertEquals("1.0.2.0", bridge.apps.first { it.id == "small.launcher.main" }.version)
        assertTrue(bridge.announced)
        assertTrue(bridge.summary().startsWith("7 个内置程序"))
    }

    @Test
    fun `type one is counted but not answered while the switch is off`() {
        val r = Recorder()
        val bridge = r.bridge(false)

        repeat(3) { bridge.receive("""{"type":1}""".toByteArray()) }

        assertEquals(3, bridge.requestsSeen)
        assertTrue(r.sent.isEmpty())
        assertEquals(null, bridge.lastReplyOk)
    }

    @Test
    fun `type one is answered once per request when the switch is on`() {
        val r = Recorder()
        val bridge = r.bridge(true)

        bridge.receive("""{"type":1}""".toByteArray())

        assertEquals(1, bridge.requestsSeen)
        // 应答必须是 AppList push：`{"type":2}` 裸回会被 DashboardProtocolController 以
        // "invalid or missing cmd" 丢掉，固件读的是 sync_apps / version / peer_version。
        val reply = r.sent.single()
        assertTrue("应答缺 type=2：$reply", reply.contains("\"type\":2"))
        assertTrue("应答缺 sync_apps：$reply", reply.contains("\"sync_apps\""))
        assertTrue("应答缺 version：$reply", reply.contains("\"version\""))
        assertTrue("应答缺 peer_version：$reply", reply.contains("\"peer_version\""))
        assertEquals(true, bridge.lastReplyOk)
        assertEquals(1, bridge.acksSent)
    }

    @Test
    fun `unknown frame types are ignored without throwing`() {
        val bridge = Recorder().bridge(false)
        bridge.receive("""{"type":9,"x":1}""".toByteArray())
        bridge.receive("not json".toByteArray())
        assertEquals(0, bridge.requestsSeen)
        assertFalse(bridge.announced)
    }

    @Test
    fun `disconnecting keeps the ids but clears the per-connection counters`() {
        val bridge = Recorder().bridge(true)
        bridge.receive(announced.toByteArray())
        bridge.receive("""{"type":1}""".toByteArray())
        bridge.disconnected()

        assertEquals(7, bridge.apps.size)
        assertEquals(0, bridge.requestsSeen)
        assertEquals(null, bridge.lastReplyOk)
    }

    @Test
    fun `summary mentions the launcher version when it is present`() {
        val bridge = Recorder().bridge(false)
        bridge.receive(JSONObject(announced).toString().toByteArray())
        assertTrue(bridge.summary().contains("桌面 1.0.2.0"))
    }
}
