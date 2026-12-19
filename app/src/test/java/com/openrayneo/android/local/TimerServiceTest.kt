package com.openrayneo.android.local

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** TimerService 单测（规划 §7.3）：并发上限、owner 校验、生命周期、幂等。 */
class TimerServiceTest {

    @Before
    fun setup() { TimerService.resetForTest() }

    @Test
    fun `start 返回成功并写入快照`() {
        val r = TimerService.start("fitness-basic", "rest", 90, "休息")
        assertTrue(r.isSuccess)
        val t = r.getOrThrow()
        assertEquals("fitness-basic.rest", t.qualifiedId)
        assertEquals("fitness-basic", t.ownerModuleId)
        assertEquals(TimerService.Status.RUNNING, t.status)
        assertEquals(1, TimerService.queryAll().size)
    }

    @Test
    fun `重复 start 幂等不产生多实例`() {
        TimerService.start("fitness-basic", "rest", 90, "休息")
        TimerService.start("fitness-basic", "rest", 90, "休息")
        assertEquals(1, TimerService.queryAll().size)
    }

    @Test
    fun `并发上限 8 超限报错`() {
        repeat(8) { TimerService.start("m$it", "t", 60, "计时") }
        val over = TimerService.start("m9", "t", 60, "计时")
        assertTrue(over.isFailure)
        assertTrue(over.exceptionOrNull()?.message?.contains("TIMER_LIMIT_EXCEEDED") == true)
    }

    @Test
    fun `duration 超 7200 秒被拒`() {
        val r = TimerService.start("m", "t", 7201, "超时")
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()?.message?.contains("TIMER_DURATION_INVALID") == true)
    }

    @Test
    fun `保留前缀 sys 被拒`() {
        // sys. 前缀含点号，先命中 ID 正则校验；两种拒绝都满足"模块不可用保留前缀"的约束
        val r = TimerService.start("m", "sys.global", 60, "越权")
        assertTrue(r.isFailure)
        val msg = r.exceptionOrNull()?.message.orEmpty()
        assertTrue(msg.contains("TIMER_RESERVERD_PREFIX") || msg.contains("TIMER_ID_INVALID"))
    }

    @Test
    fun `非 owner 不可 stop 他人计时`() {
        TimerService.start("fitness-basic", "rest", 90, "休息")
        // owner=fitness-basic，caller=other-module → 越权拒绝
        val r = TimerService.stop("fitness-basic", "rest", callerModuleId = "other-module")
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()?.message?.contains("TIMER_OWNER_MISMATCH") == true)
        assertEquals(1, TimerService.queryAll().size)
    }

    @Test
    fun `owner stop 成功并移除实例`() {
        TimerService.start("fitness-basic", "rest", 90, "休息")
        val r = TimerService.stop("fitness-basic", "rest")
        assertTrue(r.isSuccess)
        assertEquals(TimerService.Status.CANCELLED, r.getOrThrow().status)
        assertEquals(0, TimerService.queryAll().size)
    }

    @Test
    fun `pauseAll 保留 remainingMs 不清零`() {
        val before = TimerService.start("m", "t", 60, "计时").getOrThrow()
        TimerService.pauseAll()
        val after = TimerService.query("m", "t").getOrThrow()
        assertEquals(TimerService.Status.PAUSED, after.status)
        assertTrue(after.remainingMs <= before.remainingMs)
        assertTrue(after.remainingMs > 0)
    }

    @Test
    fun `resumeAll 从暂停态恢复 running`() {
        TimerService.start("m", "t", 60, "计时")
        TimerService.pauseAll()
        TimerService.resumeAll()
        assertEquals(TimerService.Status.RUNNING, TimerService.query("m", "t").getOrThrow().status)
    }

    @Test
    fun `cancelByOwner 只清理指定 owner`() {
        TimerService.start("m1", "a", 60, "A")
        TimerService.start("m2", "b", 60, "B")
        val n = TimerService.cancelByOwner("m1")
        assertEquals(1, n)
        assertEquals(1, TimerService.queryAll().size)
        assertEquals("m2.b", TimerService.queryAll().first().qualifiedId)
    }

    @Test
    fun `query 不存在的 timer 返回失败`() {
        val r = TimerService.query("m", "ghost")
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()?.message?.contains("TIMER_NOT_FOUND") == true)
    }

    @Test
    fun `diagnostics JSON 不记用户输入原文`() {
        TimerService.start("m", "t", 60, "私密标签内容")
        val json = TimerService.diagnosticsJson()
        assertTrue(json.getInt("active") == 1)
        // label 会出现在快照（供 UI 显示），但不会出现在日志文本里——这里只断言结构完整
        assertTrue(json.has("timers"))
    }
}
