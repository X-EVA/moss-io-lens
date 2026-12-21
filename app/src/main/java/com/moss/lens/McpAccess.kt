// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

/**
 * What a caller on the MCP port may not do, however it names the tool.
 *
 * `tools/call` does not look at `tools/list`, and [com.moss.lens.local.LocalHub] answers every
 * name it knows before the MCP table is consulted. Tools that belong to the in-app agent only —
 * where the user confirms on the phone — therefore have to be refused here by name.
 */
internal object McpAccess {
    /** Why MCP may not call [name], or null when it may. */
    fun refusal(name: String): String? = when {
        // 裁决 D11：外部 Agent 的计时工具一期不开放。
        name.startsWith("timer_") ->
            "TIMER_EXTERNAL_DISABLED: 外部 Agent 计时工具一期不开放，二期随工具化统一评审"
        // docs/TOOLS.md：自制工具只属于 App 内 Agent。安装会覆盖同名工具并清空它的记录，
        // App 内要用户点确认；经 MCP 进来就没有这一步。
        name.startsWith("toolbox_") ->
            "TOOLBOX_EXTERNAL_DISABLED: 自制工具的创建、安装和改条目只属于 App 内 Agent，不通过 MCP 开放；" +
                "外部 Agent 用深链 moss://tool/<id> 唤起已装的工具"
        else -> null
    }
}

/**
 * The user's go-ahead, given on the phone, for one firmware push started from outside (MCP).
 *
 * The firmware page asks the user to read the risks and tick a box before it pushes. A caller
 * that holds the MCP token used to skip all of that. Now the user picks the package on the
 * firmware page and allows one outside push of exactly that package (by SHA-256) for
 * [VALID_MS]; the push uses the approval up.
 */
internal class FirmwareConsent(private val now: () -> Long) {
    companion object {
        const val VALID_MS = 10 * 60_000L
        const val REQUIRED = "FIRMWARE_CONFIRM_REQUIRED: 外部调用不能直接把固件写进眼镜。" +
            "请在手机「固件升级」页选好同一个包，点「允许外部推送一次」并确认风险声明，10 分钟内再调用"
    }

    private var sha = ""
    private var until = 0L

    /** The user allowed one outside push of the package with this SHA-256. */
    @Synchronized fun allow(sha256: String) {
        require(sha256.length == 64 && sha256.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "需要完整的 SHA-256" }
        sha = sha256.lowercase(); until = now() + VALID_MS
    }

    /** Taken back by the user, or used up by a push that started. */
    @Synchronized fun revoke() { sha = ""; until = 0L }

    /** How long the approval is still good for; 0 when there is none. */
    @Synchronized fun remainingMs(): Long = if (sha.isEmpty()) 0L else (until - now()).coerceAtLeast(0L)

    /** The SHA-256 of the package the user approved, or null when nothing is approved (any more). */
    @Synchronized fun approved(): String? = sha.takeIf { remainingMs() > 0L }

    /**
     * The SHA-256 an outside push must be bound to.
     *
     * @param requested the `sha256` argument of the call; blank when the caller gave none
     * @throws IllegalStateException when the user approved nothing, or another package
     */
    fun bind(requested: String): String {
        val approved = checkNotNull(approved()) { REQUIRED }
        check(requested.isBlank() || requested.equals(approved, ignoreCase = true)) {
            "FIRMWARE_CONFIRM_MISMATCH: 手机上批准的是另一个包（SHA-256 ${approved.take(12)}…），与本次调用给的 sha256 不一致"
        }
        return approved
    }

    /**
     * Runs one outside push under the approval.
     *
     * @param requested the `sha256` argument of the call; blank when the caller gave none
     * @param start begins the push of the package with the approved SHA-256; true when it began
     * @return what [start] returned. A push that began uses the approval up; one that did not
     *   begin (another firmware operation is running) leaves it for the next call.
     * @throws IllegalStateException as [bind]; [start] is not called then
     */
    @Synchronized fun spend(requested: String, start: (sha256: String) -> Boolean): Boolean {
        val started = start(bind(requested))
        if (started) revoke()
        return started
    }
}
