// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/** 预检和推送共用。只向受控的缓存文件写入，校验通过后才允许发送第一帧。 */
internal data class OtaPackage(
    val manifest: ByteArray,
    val items: List<JSONObject>,
    val files: Map<String, File>,
    val archiveSize: Long,
    val sha256: String,
    val zipMd5: String?,
    val version: String,
) {
    companion object {
        const val MANIFEST = "OtaFileInfo.json"
        // 清单必须能装进单个 0x09 帧。当前内置包解压约 20 MiB，给后续资源包留余量。
        private const val MANIFEST_LIMIT = 65_000L
        private const val PACKAGE_LIMIT = 256L * 1024 * 1024

        fun prepare(
            archive: File, root: File, target: String, asZip: Boolean,
            expectedSha256: String?, dryRun: Boolean,
        ): OtaPackage {
            require(archive.isFile) { "找不到固件包" }
            require(archive.length() in 1..PACKAGE_LIMIT) { "固件包为空或超过 256 MiB" }
            val snapshot = File(root, "package.zip")
            val sha = MessageDigest.getInstance("SHA-256")
            val md5 = if (asZip) MessageDigest.getInstance("MD5") else null
            archive.inputStream().use { input ->
                snapshot.outputStream().use { output ->
                    input.copyLimited(output, PACKAGE_LIMIT, sha, md5)
                }
            }
            val hash = sha.hex()
            require(expectedSha256 == null || expectedSha256.equals(hash, ignoreCase = true)) {
                "选中的固件包已变化，请重新选包并核对"
            }
            val builtin = hash == BuiltinFirmware.SHA256
            val version = if (builtin && target.isBlank()) BuiltinFirmware.VERSION else target
            require(!builtin || version == BuiltinFirmware.VERSION) { "内置包版本应为 ${BuiltinFirmware.VERSION}" }
            require(dryRun || version.isNotBlank()) { "请指定固件包的目标版本" }
            require(version.length <= 64 && version.none { it.isISOControl() }) { "固件版本号无效" }

            ZipFile(snapshot).use { zip ->
                require(zip.size() <= 4096) { "固件包文件数过多" }
                val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
                val byPath = entries.associateBy { it.name }
                require(byPath.size == entries.size) { "固件包内有重复文件" }
                val manifest = entries.singleOrNull { it.name.substringAfterLast('/') == MANIFEST }
                    ?: error("固件包缺少唯一的 $MANIFEST")
                val prefix = manifest.name.removeSuffix(MANIFEST)
                require(prefix.isEmpty() || validName(prefix.removeSuffix("/"))) { "清单目录无效" }
                require(manifest.size in 1 until MANIFEST_LIMIT) { "清单大小无效" }
                val bytes = zip.getInputStream(manifest).use { it.readNBytes(MANIFEST_LIMIT.toInt()) }
                require(bytes.size.toLong() == manifest.size) { "清单长度不符" }
                val array = JSONArray(bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF"))
                require(array.length() > 0) { "固件清单为空" }
                val items = List(array.length()) { array.getJSONObject(it) }
                val files = linkedMapOf<String, File>()
                var remaining = PACKAGE_LIMIT
                for ((index, item) in items.withIndex()) {
                    val name = item.get("Name") as? String ?: error("清单文件名无效")
                    require(validName(name) && name != MANIFEST && name !in files) { "清单文件名无效或重复：$name" }
                    val entry = byPath[prefix + name] ?: error("固件包缺少 $name")
                    val size = item.get("Size").toString().toLongOrNull()
                    require(size != null && size in 1..remaining && size == entry.size) { "$name 大小不符或解压总量超过 256 MiB" }
                    remaining -= size
                    require(item.opt("BurnMode") is Number && !item.isNull("BurnAddr") &&
                        item.opt("BurnPath") is String) { "$name 缺少烧录信息" }
                    val out = File(root, "item-$index")
                    val digest = MessageDigest.getInstance("MD5")
                    zip.getInputStream(entry).use { input ->
                        out.outputStream().use { input.copyLimited(it, size, digest) }
                    }
                    require(out.length() == size && digest.hex().equals(item.getString("Md5"), ignoreCase = true)) {
                        "$name 长度或 MD5 校验失败"
                    }
                    files[name] = out
                }
                require(!asZip || entries.size == files.size + 1) { "ZIP 直装包中存在清单外的文件" }
                return OtaPackage(bytes, items, if (asZip) mapOf(archive.name to snapshot) else files,
                    snapshot.length(), hash, md5?.hex(), version)
            }
        }

        private fun validName(name: String) = name.isNotBlank() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && '\u0000' !in name

        fun copyArchive(input: InputStream, out: OutputStream) = input.copyLimited(out, PACKAGE_LIMIT)

        private fun InputStream.copyLimited(
            out: OutputStream, limit: Long, digest: MessageDigest? = null, second: MessageDigest? = null,
        ) {
            val buffer = ByteArray(64 * 1024)
            var remaining = limit
            while (true) {
                val n = read(buffer)
                if (n < 0) break
                remaining -= n
                require(remaining >= 0) { "固件数据超出大小限制" }
                digest?.update(buffer, 0, n)
                second?.update(buffer, 0, n)
                out.write(buffer, 0, n)
            }
        }

        private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
    }
}
