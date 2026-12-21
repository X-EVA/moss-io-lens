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
         * @param running what the glasses say they run now ([MossFirmware], asked after the reconnect)
         */
        fun of(stage: String, sameVersion: Boolean, sha256: String, running: MossFirmwareState): OtaOutcome? {
            if (stage != "completed") return null
            if (sha256.equals(BuiltinFirmware.SHA256, ignoreCase = true)) {
                if (running.busy || !running.checked) {
                    return OtaOutcome(Proof.PENDING, "版本号已回报；眼镜是否以 ${BuiltinFirmware.IDENT} 应答还没核对到（连着眼镜时自动核对）")
                }
                if (running.glassly && running.firmwareVersion == BuiltinFirmware.IDENT) {
                    return OtaOutcome(Proof.CONFIRMED, "已确认：眼镜以 ${BuiltinFirmware.IDENT} 应答，内置包在运行")
                }
                val now = if (running.found) "${running.edition} ${running.firmwareVersion}".trim() else "没有应答 Glassly 查询"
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
