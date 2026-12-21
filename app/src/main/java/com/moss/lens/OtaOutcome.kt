// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

/**
 * What the phone can actually say about a flash the update channel reported as `completed`.
 *
 * `completed` means: the glasses came back, report the target version number and say the update
 * was validated. That is proof of a new install only when the version number changed. The bundled
 * package carries the same number as the stock firmware it is built on, so for it the proof is the
 * firmware's own identity on the Glassly channel ([BuiltinFirmware.IDENT]); a stock system does
 * not answer there at all.
 */
internal data class OtaOutcome(val proof: Proof, val text: String) {
    enum class Proof {
        /** The glasses answer with the identity of the package that was flashed. */
        CONFIRMED,
        /** The glasses report the target version but do not run what was flashed. */
        CONTRADICTED,
        /** The identity is still being asked for. */
        PENDING,
        /** The version number changed to the target; nothing else can be checked for this package. */
        VERSION_ONLY,
        /** Same version before and after, and no identity to check: nothing proves the install. */
        UNPROVEN,
    }

    companion object {
        /**
         * @param stage the update session's stage; anything but `completed` has no outcome yet
         * @param sameVersion the glasses reported the target version before the flash already
         * @param sha256 the SHA-256 of the package that was sent
         * @param running what the glasses of this session said they run when asked after it
         *   ([OtaEvidence]); null when they have not been asked since
         * @param present the glasses of this session are the ones connected now
         */
        fun of(stage: String, sameVersion: Boolean, sha256: String, running: MossFirmwareState?, present: Boolean = true): OtaOutcome? {
            if (stage != "completed") return null
            if (sha256.equals(BuiltinFirmware.SHA256, ignoreCase = true)) {
                if (running == null || running.busy || !running.checked) {
                    return OtaOutcome(
                        Proof.PENDING,
                        if (present) "版本号已回报；眼镜是否以 ${BuiltinFirmware.IDENT} 应答还没核对到（正在问）"
                        else "版本号已回报；刷的那副眼镜现在不在线（或连着的是另一副），还没问到它运行的是什么，重新连上它会自动再问",
                    )
                }
                if (running.glassly && running.firmwareVersion == BuiltinFirmware.IDENT) {
                    return OtaOutcome(Proof.CONFIRMED, "已确认：眼镜以 ${BuiltinFirmware.IDENT} 应答，内置包在运行")
                }
                // 原厂固件不认识这条查询，所以「没有应答」就是它的样子；应答晚了也是这个结果，可在上面「重新检测」再问一次。
                val now = if (running.found) "${running.edition} ${running.firmwareVersion}".trim() else "在等待时间内没有应答 Glassly 查询"
                return OtaOutcome(
                    Proof.CONTRADICTED,
                    "眼镜回报了目标版本号，但没有以 ${BuiltinFirmware.IDENT} 应答（当前：$now）。" +
                        if (sameVersion) "内置包与原厂同为 ${BuiltinFirmware.VERSION}，版本号分不出两者：新固件可能没有写入、已被回滚，或眼镜还没真正重启"
                        else "版本号变了说明系统包装上了，但 Glassly 模块没有在运行",
                )
            }
            return if (sameVersion) {
                OtaOutcome(Proof.UNPROVEN, "版本号与刷前相同：只能说明眼镜重启并通过了校验，不能证明新固件已生效")
            } else {
                OtaOutcome(Proof.VERSION_ONLY, "眼镜重启后回报了目标版本号")
            }
        }
    }
}

/**
 * What the glasses of one finished update session said they run, asked after that session.
 *
 * The verdict of a session must not follow whichever glasses happen to be connected: connect a
 * second pair that runs the package, and a flash that never reached the first pair would turn
 * into "confirmed". So an answer counts only when it comes from the glasses the session flashed
 * (same Bluetooth address) and was asked after the session ended.
 *
 * Link changes and the end of a session arrive on the main thread, probe results on a worker.
 */
internal class OtaEvidence {
    private var run = 0
    private var device: String? = null
    private var connected: String? = null
    private var answer: MossFirmwareState? = null

    /** These glasses are fully connected now. Call before the probe of this connection starts. */
    @Synchronized fun linkUp(address: String?) { connected = address }

    /** Nothing is connected. Call after the probe state of the old connection was dropped. */
    @Synchronized fun linkDown() { connected = null }

    /** Session [run] ended with `completed` on [device]. Earlier answers say nothing about it. */
    @Synchronized fun completed(run: Int, device: String?) {
        this.run = run
        this.device = device
        answer = null
    }

    /** A probe of the connected glasses ended with [probe]. Only the session's own glasses count. */
    @Synchronized fun probed(probe: MossFirmwareState) {
        if (run == 0 || !probe.checked || probe.busy || !present(run)) return
        answer = probe
    }

    /** The answer for session [run]; null when its glasses have not been asked since it ended. */
    @Synchronized fun answerFor(run: Int): MossFirmwareState? = if (run == this.run) answer else null

    /** The glasses of session [run] are the ones connected now. */
    @Synchronized fun present(run: Int): Boolean =
        run == this.run && !device.isNullOrBlank() && device.equals(connected, ignoreCase = true)
}
