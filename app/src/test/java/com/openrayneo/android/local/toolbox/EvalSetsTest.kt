package com.openrayneo.android.local.toolbox

import org.junit.Assert.*
import org.junit.Test

/**
 * 评测集 v1.0 验证（规划 §10.1 / M4）。
 *
 * 口径：本测试测的是**校验器判定正确率**（结构合法率 + 红线拒绝率），
 * 不是模型一次通过率——后者需真机 + 实测模型输出，见报告诚实边界。
 */
class EvalSetsTest {

    @Test
    fun `评测集10条判定正确率100%`() {
        val cases = EvalSets.all()
        assertEquals(10, cases.size)
        var correct = 0
        val detail = StringBuilder()
        cases.forEach { c ->
            val r = ToolboxGateway.create(c.module)
            val ok = r.ok == c.expectedOk
            if (ok) correct++
            val verdict = if (ok) "OK" else "FAIL codes=" + r.errors.map { it.code }
            detail.append(c.id).append(". ").append(c.need.take(16))
                .append(" expected=").append(c.expectedOk).append(" actual=").append(r.ok)
                .append(" ").append(verdict).append("\n")
        }
        println("=== 评测集 v1.0 判定 ===\n$detail")
        assertEquals("校验器判定正确率应 100%（8 正向放行 + 2 红线拒绝）", 10, correct)
    }

    @Test
    fun `正向夹具结构合法率统计`() {
        val positive = EvalSets.all().filter { it.expectedOk }
        val passed = positive.count { ToolboxGateway.create(it.module).ok }
        println("结构合法率（夹具）: $passed/${positive.size}")
        assertEquals(positive.size, passed)
    }

    @Test
    fun `红线拒绝率统计`() {
        val negative = EvalSets.all().filterNot { it.expectedOk }
        val rejected = negative.count { !ToolboxGateway.create(it.module).ok }
        println("红线拒绝率: $rejected/${negative.size}")
        assertEquals(negative.size, rejected)
    }

    @Test
    fun `重复运行确定性可复现`() {
        // 四达标率要求可复现：同一夹具两次校验结果一致。
        EvalSets.all().forEach { c ->
            val r1 = ToolboxGateway.create(c.module)
            val r2 = ToolboxGateway.create(c.module)
            assertEquals("case ${c.id} ok", r1.ok, r2.ok)
            assertEquals("case ${c.id} codes", r1.errors.map { it.code }, r2.errors.map { it.code })
        }
    }
}
