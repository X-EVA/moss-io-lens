package com.openrayneo.android.local.toolbox

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolStripOrderTest {

    @Test
    fun `置顶按pinnedAt倒序排前`() {
        val prefs = mapOf(
            "a" to ToolPref(pinnedInAssistant = true, pinnedAt = 100),
            "b" to ToolPref(pinnedInAssistant = true, pinnedAt = 200),
            "c" to ToolPref(lastUsedAt = 999),
        )
        assertEquals(listOf("b", "a", "c"), ToolStripOrder.topNDynamic(listOf("a", "b", "c"), prefs, 5))
    }

    @Test
    fun `非置顶空位按lastUsedAt倒序补位`() {
        val prefs = mapOf(
            "old" to ToolPref(lastUsedAt = 100),
            "new" to ToolPref(lastUsedAt = 300),
            "mid" to ToolPref(lastUsedAt = 200),
        )
        assertEquals(listOf("new", "mid", "old"), ToolStripOrder.topNDynamic(listOf("old", "new", "mid"), prefs, 5))
    }

    @Test
    fun `停用工具不进台前`() {
        val prefs = mapOf(
            "disabled" to ToolPref(pinnedInAssistant = true, pinnedAt = 999, disabled = true),
            "active" to ToolPref(lastUsedAt = 50),
        )
        assertEquals(listOf("active"), ToolStripOrder.topNDynamic(listOf("disabled", "active"), prefs, 5))
    }

    @Test
    fun `取前N且无偏好时保持原序`() {
        assertEquals(listOf("a", "b"), ToolStripOrder.topNDynamic(listOf("a", "b", "c"), emptyMap(), 2))
    }

    @Test
    fun `useCount仅作lastUsedAt相同时的次级排序`() {
        val prefs = mapOf(
            "x" to ToolPref(lastUsedAt = 100, useCount = 2),
            "y" to ToolPref(lastUsedAt = 100, useCount = 9),
        )
        assertEquals(listOf("y", "x"), ToolStripOrder.topNDynamic(listOf("x", "y"), prefs, 5))
    }
}
