// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext

class OtaControllerTest {
    @get:Rule val temp = TemporaryFolder()
    private val bundled = File("src/main/assets", BuiltinFirmware.ASSET)
    private val sent = mutableListOf<ProtocolCodec.Message>()
    private val callbacks = mutableListOf<(Result<Unit>) -> Unit>()
    private val target = "1.0.8.13"
    private val info = """{"OsVersion":"Strix OS $target","PackageTypes":["files","zip"],"OtaValidationConfirmed":true}"""
    private val item = """{"Name":"ap.bin","Size":3,"Md5":"900150983cd24fb0d6963f7d28e17f72","BurnMode":1,"BurnAddr":"0","BurnPath":""}"""
    private var clock = 0L
    private val ota by lazy { controller() }

    private fun controller(io: CoroutineDispatcher = Dispatchers.Unconfined) = OtaController(
        temp.root, null, { frame, done ->
            val decoded = ProtocolCodec.StreamDecoder().append(frame).single()
            assertEquals(9, decoded.protocol)
            sent += ProtocolCodec.message(decoded.payload)
            callbacks += done
        }, {}, CoroutineScope(Dispatchers.Unconfined), io, now = { clock },
    )

    @After fun close() = ota.close()

    private fun archive(manifest: String = "[$item]", payload: String = "abc", prefix: String = ""): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { out ->
            for ((name, text) in mapOf("OtaFileInfo.json" to manifest, "ap.bin" to payload)) {
                out.putNextEntry(ZipEntry(prefix + name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }

    private fun receive(type: Int, body: String = "{}") {
        val frame = ProtocolCodec.display(9, 11, type, body)
        ota.receive(ProtocolCodec.StreamDecoder().append(frame).single())
    }

    private fun transfer(file: File, mode: String = "files") {
        assertTrue(ota.start(file, target, packageType = mode, deviceAddress = "A"))
        receive(1, info)
        receive(2, """{"BatteryLevel":85}""")
        for (type in listOf(3, 11, 4)) receive(type, """{"Result":true}""")
        receive(5)
        receive(6)
        assertEquals(listOf(1, 2, 3, 11, 4, 5, 6), sent.map { it.type })
        assertEquals(file.length(), JSONObject(sent[2].json!!).getLong("OtaSize"))
        assertEquals("Strix OS $target", JSONObject(sent[5].json!!).getString("OtaVersion"))
        assertEquals("transferring", ota.stage)
    }

    @Test fun bundledPackageAndPublishedCopyPassOfflineProbeWithoutFrames() {
        assertEquals(BuiltinFirmware.SIZE, bundled.length())
        assertEquals(BuiltinFirmware.SHA256, BuiltinFirmware.identify(bundled))
        assertEquals(BuiltinFirmware.SHA256, BuiltinFirmware.identify(File("..", BuiltinFirmware.ASSET)))
        var result: JSONObject? = null
        ota.start(bundled, "", dryRun = true, onProbe = { result = it })
        assertEquals("ready", result!!.getString("stage"))
        assertEquals(target, ota.version)
        assertEquals(BuiltinFirmware.SHA256, result!!.getString("sha256"))
        assertEquals(20_084_272L, result!!.getLong("total"))
        assertTrue(sent.isEmpty())
    }

    @Test fun bundledApIsServedInRequestedSlicesOverTheRealCodec() {
        transfer(bundled)
        val image = java.util.zip.ZipFile(bundled).use { zip ->
            zip.getInputStream(zip.getEntry("nuttx_ap.bin")).use { it.readBytes() }
        }
        var start = 0
        while (start < image.size) {
            val size = minOf(64_000, image.size - start)
            receive(7, """{"Name":"nuttx_ap.bin","Start":$start,"Size":$size}""")
            assertEquals(7, sent.last().type)
            assertArrayEquals(image.copyOfRange(start, start + size), sent.last().audio)
            start += size
        }
        assertEquals(image.size.toLong(), ota.status().getLong("sent"))
        assertEquals("transferring", ota.stage)
    }

    @Test fun sameSizeReplacementCannotBeUsedAsBuiltinAndFailedImportPreservesSelection() {
        val dest = archive()
        val previous = dest.readBytes()
        val replacement = bundled.copyTo(temp.newFile(), overwrite = true)
        // ZIP 时间字段不同，不改变数据或文件长度。
        val data = replacement.readBytes()
        data[10] = (data[10].toInt() xor 1).toByte()
        replacement.writeBytes(data)
        assertEquals(BuiltinFirmware.SIZE, replacement.length())
        assertNotEquals(BuiltinFirmware.SHA256, BuiltinFirmware.identify(replacement))
        assertThrows(IllegalArgumentException::class.java) {
            replacement.inputStream().use { BuiltinFirmware.replace(dest, it, builtin = true) }
        }
        assertArrayEquals(previous, dest.readBytes())
        assertFalse(temp.root.listFiles()!!.any { it.extension == "part" })
        ota.start(replacement, target, expectedSha256 = BuiltinFirmware.SHA256)
        assertEquals("failed", ota.stage)
        assertTrue(sent.isEmpty())
    }

    @Test fun rejectWrongBuiltinVersionOrUnknownExternalVersion() {
        ota.start(bundled, "1.0.7.22")
        assertEquals("failed", ota.stage)
        ota.start(archive(), "")
        assertEquals("failed", ota.stage)
        assertTrue(sent.isEmpty())
    }

    @Test fun damagedOrAmbiguousPackagesFailBeforeFirstFrameInBothModes() {
        val bad = listOf(
            archive(payload = "bad"), archive(payload = "ab"), archive("[]"),
            archive("[$item,$item]"), archive("[$item]".replace("ap.bin", "missing.bin")),
            archive("[$item]".replace("ap.bin", "../ap.bin")), archive(" ".repeat(65_000) + "[$item]"),
        )
        for (file in bad) for (mode in listOf("zip", "files")) {
            assertTrue(ota.start(file, target, packageType = mode))
            assertEquals("failed", ota.stage)
        }
        assertTrue(sent.isEmpty())
    }

    @Test fun invalidVersionUnsupportedTypeAndLowBatteryStopBeforeCommit() {
        ota.start(archive(), target)
        receive(1)
        assertEquals("failed", ota.stage)
        ota.start(archive(), target, packageType = "zip")
        receive(1, info.replace(",\"zip\"", ""))
        assertEquals("failed", ota.stage)
        ota.start(archive(), target)
        receive(1, info)
        receive(2, """{"BatteryLevel":49}""")
        assertEquals("failed", ota.stage)
        assertEquals(listOf(1, 1, 1, 2), sent.map { it.type })
    }

    @Test fun originalManifestAndCheckedBytesSurviveReplacingTheSelectedFile() {
        val file = archive(prefix = "ota/")
        transfer(file)
        assertEquals("[$item]", sent.last().json)
        file.writeText("replaced")
        repeat(2) { receive(7, """{"Name":"ap.bin","Start":0,"Size":3}""") }
        assertArrayEquals("abc".toByteArray(), sent.last().audio)
        assertEquals(100, ota.progress)
    }

    @Test fun zipSlicesUseTheVerifiedSnapshot() {
        val file = archive()
        val original = file.readBytes()
        transfer(file, "zip")
        file.writeText("replaced")
        receive(7, """{"Name":"${file.name}","Start":0,"Size":${original.size}}""")
        assertArrayEquals(original, sent.last().audio)
    }

    @Test fun onlyConfirmedVersionAfterReconnectCompletesSameVersionFlash() {
        transfer(archive())
        // The glasses pull the image before they install it, and the first slice is written out.
        receive(7, """{"Name":"ap.bin","Start":"0","Size":"2"}""")
        callbacks.last()(Result.success(Unit))
        receive(7, """{"Name":"ap.bin","Start":"2","Size":"1"}""")
        receive(9)
        // The write of the last slice fails because the glasses reboot: that must not end the wait.
        callbacks.last()(Result.failure(IllegalStateException("reboot")))
        receive(1, info)
        assertEquals("installing", ota.stage)
        assertEquals(7, sent.last().type)
        ota.disconnected()
        clock += MIN_REBOOT_AWAY_MS // 离开够久才算重启（F7）
        ota.connected("A")
        assertEquals(1, sent.last().type)
        receive(1, info.replace("true", "false"))
        receive(1, """{"OsVersion":"Strix OS $target"}""")
        assertEquals("verifying", ota.stage)
        receive(1, info)
        assertEquals("completed", ota.stage)
        assertFalse(ota.running)
        assertEquals(1, sent.last().type)
    }

    @Test fun wrongDeviceOrVersionCannotConfirmInstallation() {
        for (address in listOf("A", "B")) {
            sent.clear()
            transfer(archive())
            // A slice was written out: the cases below must fail for their own reason, not
            // because nothing was transferred.
            receive(7, """{"Name":"ap.bin","Start":"0","Size":"3"}""")
            callbacks.last()(Result.success(Unit))
            receive(9)
            ota.disconnected()
            clock += MIN_REBOOT_AWAY_MS // 离开够久才算重启（F7）
            ota.connected(address)
            receive(1, if (address == "A") info.replace(target, "1.0.7.22") else info)
            assertEquals("failed", ota.stage)
            val reason = ota.status().getString("error")
            assertTrue(reason, reason.contains(if (address == "A") "重启后版本不符" else "重连设备与升级前不一致"))
            assertFalse(ota.running)
            assertFalse(sent.any { it.type == 10 })
        }
    }

    @Test fun onlySlicesThatWereWrittenOutCountAsTransferred() {
        // The only slice is handed to the link, type 9 arrives, then the write fails: the phone
        // has no record that the glasses got a single byte.
        transfer(archive())
        receive(7, """{"Name":"ap.bin","Start":"0","Size":"3"}""")
        receive(9)
        callbacks.last()(Result.failure(IllegalStateException("reboot")))
        ota.disconnected()
        clock += MIN_REBOOT_AWAY_MS // 离开够久才算重启（F7）
        ota.connected("A")
        receive(1, info)
        assertEquals("failed", ota.stage)
        assertEquals(3L, ota.status().getLong("sent"))
        assertEquals(0L, ota.status().getLong("served"))
        assertTrue(ota.status().getString("error").contains("没有一段成功写出"))

        // The same order with a write that did succeed, reported after type 9: it counts.
        sent.clear()
        transfer(archive())
        receive(7, """{"Name":"ap.bin","Start":"0","Size":"3"}""")
        receive(9)
        callbacks.last()(Result.success(Unit))
        ota.disconnected()
        clock += MIN_REBOOT_AWAY_MS // 离开够久才算重启（F7）
        ota.connected("A")
        receive(1, info)
        assertEquals("completed", ota.stage)
        assertEquals(3L, ota.status().getLong("served"))
    }

    @Test fun theWaitForTheRebootHasOneDeadlineHoweverOftenTheLinkDrops() {
        transfer(archive())
        receive(7, """{"Name":"ap.bin","Start":"0","Size":"3"}""")
        callbacks.last()(Result.success(Unit))
        assertEquals(0L, ota.rebootWaitLeftMs)
        receive(9)
        assertEquals(OTA_REBOOT_WAIT_MS, ota.rebootWaitLeftMs)
        clock += 60_000
        ota.disconnected()
        assertEquals(OTA_REBOOT_WAIT_MS - 60_000, ota.rebootWaitLeftMs)
        // Back for a moment, gone again before the glasses confirmed anything. The link has to
        // be away long enough to look like a reboot (F7) before the version is believed.
        clock += MIN_REBOOT_AWAY_MS
        ota.connected("A")
        assertEquals("verifying", ota.stage)
        // The version query that cannot be written during the reboot does not end the session.
        callbacks.last()(Result.failure(IllegalStateException("link lost")))
        assertEquals("verifying", ota.stage)
        clock += 60_000
        ota.disconnected()
        assertEquals("installing", ota.stage)
        assertEquals(OTA_REBOOT_WAIT_MS - 120_000 - MIN_REBOOT_AWAY_MS, ota.rebootWaitLeftMs)
        clock += OTA_REBOOT_WAIT_MS
        assertEquals(0L, ota.rebootWaitLeftMs)
        // A cancelled session waits for nobody.
        ota.cancel()
        assertFalse(ota.awaitingReboot)
    }

    @Test fun overlappingStartAndStaleWriteCallbackCannotChangeTheActiveTransfer() {
        val file = archive()
        ota.start(file, target)
        assertFalse(ota.start(file, target, dryRun = true))
        ota.cancel()
        assertTrue(ota.start(file, target))
        callbacks.first()(Result.failure(IllegalStateException("old link")))
        assertEquals("preflightVersion", ota.stage)
        ota.disconnected()
        assertEquals("failed", ota.stage)
    }

    @Test fun badSliceOrPeerFailureEndsSessionWithoutSendingFirmware() {
        transfer(archive())
        receive(7, """{"Name":"ap.bin","Start":4294967296,"Size":3}""")
        assertEquals("failed", ota.stage)
        assertFalse(sent.any { it.type == 7 })
        sent.clear()
        transfer(archive())
        receive(10, """{"errcode":5}""")
        assertEquals("failed", ota.stage)
        assertFalse(sent.any { it.type == 10 })
    }

    @Test fun invalidPreflightStopsBeforeTransferAndIgnoresOutOfOrderInstall() {
        ota.start(archive(), target)
        receive(1, info)
        receive(2, """{"BatteryLevel":90}""")
        receive(3, """{"Result":true}""")
        receive(9)
        assertEquals("preflightIdle", ota.stage)
        receive(11, """{"Result":false}""")
        assertEquals("failed", ota.stage)
        assertEquals(listOf(1, 2, 3, 11), sent.map { it.type })
    }

    @Test fun cancelledPreparationCannotStartSending() {
        val queue = ArrayDeque<Runnable>()
        val paused = controller(object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
        })
        try {
            paused.start(archive(), target)
            assertEquals("preparing", paused.stage)
            paused.cancel()
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertEquals("cancelled", paused.stage)
            assertTrue(sent.isEmpty())
        } finally {
            paused.close()
        }
    }
}
