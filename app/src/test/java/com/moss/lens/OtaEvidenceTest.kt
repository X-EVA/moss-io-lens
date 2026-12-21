// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the phone may claim once the glasses are back after type 9.
 *
 * The version report is the only thing the stock update channel offers, and it cannot tell a new
 * install from the old system when both carry the same version number — which is the normal case
 * for the bundled package (stock 1.0.8.13 → Glassly on 1.0.8.13). These tests pin down what is
 * said in the cases where the version alone proves nothing.
 */
class OtaEvidenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val bundled = File("src/main/assets", BuiltinFirmware.ASSET)
    private val inbox = ArrayDeque<ProtocolCodec.Frame>()
    private lateinit var ota: OtaController

    private fun use(glasses: FakeGlasses, now: () -> Long = { System.nanoTime() / 1_000_000 }): OtaController {
        ota = OtaController(
            temp.root, null,
            { bytes, done ->
                glasses.feed(bytes).forEach { inbox.addLast(ProtocolCodec.StreamDecoder().append(it).single()) }
                done(Result.success(Unit))
            },
            {},
            CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined,
            {},
            now,
        )
        return ota
    }

    @After fun close() { if (::ota.isInitialized) ota.close() }

    private fun pump() {
        var guard = 0
        while (inbox.isNotEmpty()) {
            ota.receive(inbox.removeFirst())
            check(++guard <= 200_000) { "协议对端没有收敛，App 停在 ${ota.stage}" }
        }
    }

    private fun flashAndReturn(glasses: FakeGlasses): OtaController {
        var clock = 0L
        val ota = use(glasses) { clock }
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("installing", ota.stage)
        ota.disconnected()
        glasses.reboot()
        // 真重启：链路要离开够久，同版本刷入时才认这个版本号（F7）。
        clock += MIN_REBOOT_AWAY_MS
        ota.connected("A")
        pump()
        return ota
    }

    @Test fun anInstallSignalWithNoByteServedIsNotASuccessfulFlash() {
        // The glasses answered type 9 without asking for a single slice, came back and report the
        // version they had before. Nothing shows that anything was written.
        val ota = flashAndReturn(FakeGlasses(osVersion = "Strix OS ${BuiltinFirmware.VERSION}", keepEverything = true))
        assertEquals(0L, ota.status().getLong("sent"))
        assertEquals("failed", ota.stage)
        assertTrue(ota.error!!.contains("没有索取"))
        assertFalse(ota.running)
    }

    @Test fun aSameVersionFlashSaysThatTheVersionProvesNothing() {
        val ota = flashAndReturn(FakeGlasses(osVersion = "Strix OS ${BuiltinFirmware.VERSION}"))
        assertEquals("completed", ota.stage)
        val status = ota.status()
        assertEquals("Strix OS ${BuiltinFirmware.VERSION}", status.getString("previousVersion"))
        assertTrue(status.getBoolean("sameVersion"))
        assertNull(ota.error)
    }

    @Test fun aVersionChangeIsEvidenceOfTheInstall() {
        val ota = flashAndReturn(FakeGlasses(osVersion = "Strix OS 1.0.7.22"))
        assertEquals("completed", ota.stage)
        val status = ota.status()
        assertEquals("Strix OS 1.0.7.22", status.getString("previousVersion"))
        assertFalse(status.getBoolean("sameVersion"))
    }

    @Test fun theVerdictForTheBundledPackageNeedsTheGlasslyIdentity() {
        fun verdict(stage: String, same: Boolean, moss: MossFirmwareState, sha: String = BuiltinFirmware.SHA256) =
            checkNotNull(OtaOutcome.of(stage, same, sha, moss)) { "a completed flash has an outcome" }

        val glassly = MossFirmwareState(checked = true, found = true, kind = "glassly", firmwareVersion = BuiltinFirmware.IDENT)
        val stock = MossFirmwareState(checked = true, found = false, kind = "stock")
        val older = glassly.copy(firmwareVersion = "GLASSLYCFW-IO/110")

        // The bundled package is known to answer with its identity: that, not the version, is the proof.
        assertEquals(OtaOutcome.Proof.CONFIRMED, verdict("completed", true, glassly).proof)
        assertEquals(OtaOutcome.Proof.CONTRADICTED, verdict("completed", true, stock).proof)
        assertEquals(OtaOutcome.Proof.CONTRADICTED, verdict("completed", false, stock).proof)
        assertEquals(OtaOutcome.Proof.CONTRADICTED, verdict("completed", true, older).proof)
        // Still asking the glasses: no verdict yet, in either direction.
        assertEquals(OtaOutcome.Proof.PENDING, verdict("completed", true, MossFirmwareState(busy = true)).proof)
        assertEquals(OtaOutcome.Proof.PENDING, verdict("completed", true, MossFirmwareState()).proof)

        // Any other package: the version is all there is.
        assertEquals(OtaOutcome.Proof.VERSION_ONLY, verdict("completed", false, stock, sha = "ab".repeat(32)).proof)
        assertEquals(OtaOutcome.Proof.UNPROVEN, verdict("completed", true, stock, sha = "ab".repeat(32)).proof)

        // No verdict about an install that did not finish.
        assertNull(OtaOutcome.of("installing", true, BuiltinFirmware.SHA256, glassly))
        assertNull(OtaOutcome.of("failed", true, BuiltinFirmware.SHA256, glassly))

        // The glasses of the session were not asked since: no verdict, whether they are here or not.
        for (present in listOf(true, false)) {
            assertEquals(OtaOutcome.Proof.PENDING, checkNotNull(OtaOutcome.of("completed", true, BuiltinFirmware.SHA256, null, present)).proof)
        }
    }

    @Test fun glassesStillValidatingTheLastUpgradeRefuseTheSession() {
        // The fake used to answer "confirmed / idle" unconditionally, so nothing pinned the two
        // preflight refusals the real glasses can make.
        val ota = use(FakeGlasses(validationState = "validating"))
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertTrue(ota.error!!.contains("校验"))
        assertEquals(0L, ota.status().getLong("sent"))
    }

    @Test fun anUnconfirmedPreviousUpgradeRefusesTheSession() {
        val ota = use(FakeGlasses(validationConfirmed = false))
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("failed", ota.stage)
        assertTrue(ota.error!!.contains("尚未确认"))
        assertEquals(0L, ota.status().getLong("sent"))
    }

    @Test fun aLinkBlipAfterInstallIsNotMistakenForAReboot() {
        // F7：固件侧没有启动计数，手机分不出抖动和重启。抖动之后旧系统还在跑，
        // 它会回报刷前的版本号，同版本刷入时这就等于一次假成功。
        var clock = 0L
        val ota = use(FakeGlasses(osVersion = "Strix OS ${BuiltinFirmware.VERSION}"), now = { clock })
        assertTrue(ota.start(bundled, BuiltinFirmware.VERSION, deviceAddress = "A"))
        pump()
        assertEquals("installing", ota.stage)
        assertTrue(ota.status().getBoolean("sameVersion"))

        ota.disconnected()
        clock += 2_000 // 只离开 2 秒
        ota.connected("A")
        assertEquals("installing", ota.stage)

        ota.disconnected()
        clock += MIN_REBOOT_AWAY_MS + 1_000 // 这次是真的重启回来了
        ota.connected("A")
        assertEquals("verifying", ota.stage)
    }

    @Test fun theVerdictOfASessionDoesNotFollowWhicheverGlassesAreConnected() {
        val r111 = MossFirmwareState(checked = true, found = true, kind = "glassly", firmwareVersion = BuiltinFirmware.IDENT)
        val stock = MossFirmwareState(checked = true, found = false, kind = "stock")
        val evidence = OtaEvidence()

        // Glasses A are flashed. What they answered before the session ended does not count.
        evidence.linkUp("AA:01")
        evidence.probed(r111)
        evidence.completed(1, "AA:01")
        assertNull(evidence.answerFor(1))
        assertTrue(evidence.present(1))
        // A probe that is still running is no answer.
        evidence.probed(MossFirmwareState(busy = true))
        evidence.probed(MossFirmwareState())
        assertNull(evidence.answerFor(1))
        // A answers as a stock system: that is the evidence for session 1.
        evidence.probed(stock)
        assertEquals(stock, evidence.answerFor(1))

        // A leaves; glasses B, which do run the package, connect. Session 1 was not about B.
        evidence.linkDown()
        evidence.linkUp("BB:02")
        assertFalse(evidence.present(1))
        evidence.probed(r111)
        assertEquals(stock, evidence.answerFor(1))

        // A comes back and now answers with the identity (the real reboot came later): updated.
        evidence.linkDown()
        evidence.probed(r111)
        assertEquals(stock, evidence.answerFor(1))
        evidence.linkUp("aa:01")
        evidence.probed(r111)
        assertEquals(r111, evidence.answerFor(1))

        // The next session starts without evidence, and the old one is not reported under its number.
        evidence.completed(2, "AA:01")
        assertNull(evidence.answerFor(2))
        assertNull(evidence.answerFor(1))
    }
}
