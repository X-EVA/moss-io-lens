// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.security.MessageDigest

/**
 * 随 App 一起分发的固件包。
 *
 * 目的很朴素：测试者不该为了试一次推送先去别处找包。APK 里带一份 [ASSET]，
 * 页面上点「使用内置包」就把它解到应用私有目录（和手动选包落在同一个位置），
 * 之后的预检 / 推送走的是完全相同的代码路径。
 *
 * 内置包是自建固件（原厂 1.0.8.13 的 nuttx_ap + Glassly r111 完整 CFW 模块，
 * 119,960 字节，身份串 `GLASSLYCFW-IO/111`），**没有在真机上验证过**。
 * 它在 Renode 台架上跑通了完整 smoke test（配对 / IDENT / DIAG / PAGE / RASTER /
 * 手势），但台架不建模刷写后的重启与 OTA 校验，那部分只能真机验。
 * 它只是省掉了「找包」这一步，不代表刷它更安全。
 */
object BuiltinFirmware {
    /** APK assets 里的路径。 */
    const val ASSET = "firmware/moss-firmware-1.0.8.13-r111.zip"

    /** 写进 OtaVersion 的版本号。 */
    const val VERSION = "1.0.8.13"

    /** 包字节数，用于「内置包是否已解出来」的快速判断。 */
    const val SIZE = 11_400_541L

    /** 整包 SHA-256，页面展示前 12 位。 */
    const val SHA256 = "24e898f0888e6a15e671e5ae433b93de18e8b6026d05987a320fe4a251492617"

    /** 给人看的名字。 */
    const val LABEL = "Glassly r111 自建包 1.0.8.13"

    /**
     * 这份固件在 Glassly 通道（0xF0 QUERY → IDENT）上报的身份串。包的版本号和原厂一样是
     * [VERSION]，所以「刷进去了没有」只能靠它判断，见 [OtaOutcome]。
     */
    const val IDENT = "GLASSLYCFW-IO/111"

    fun shortSha(): String = SHA256.take(12)

    /** 用于来源显示和确认时绑定文件内容。只能在 IO 线程执行。 */
    internal fun identify(file: File): String {
        ZipFile(file).use { zip ->
            require(zip.entries().asSequence().any {
                !it.isDirectory && it.name.substringAfterLast('/') == OtaPackage.MANIFEST
            }) { "包内没有 ${OtaPackage.MANIFEST}" }
        }
        return sha256(file)
    }

    fun ensure(context: Context, dest: File): File {
        if (dest.isFile && dest.length() == SIZE && sha256(dest) == SHA256) return dest
        context.assets.open(ASSET).use { replace(dest, it, builtin = true) }
        return dest
    }

    /** 在目标目录写临时文件，验证成功后再原子替换，失败保留之前的选择。 */
    internal fun replace(dest: File, input: InputStream, builtin: Boolean = false): String {
        val tmp = File.createTempFile("firmware-", ".part", dest.parentFile)
        try {
            tmp.outputStream().use { OtaPackage.copyArchive(input, it) }
            val hash = identify(tmp)
            require(!builtin || (tmp.length() == SIZE && hash == SHA256)) { "内置包大小或 SHA-256 校验失败" }
            check(tmp.renameTo(dest)) { "无法保存固件包" }
            return hash
        } finally {
            tmp.delete()
        }
    }

    /** 校验解出来的包和内置常量是否一致；不一致说明包被换过。 */
    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
