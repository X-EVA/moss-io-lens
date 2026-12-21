// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How long the phone keeps looking for glasses it lost.
 *
 * The update session waits [OTA_REBOOT_WAIT_MS] for the glasses to come back after type 9. The
 * supervisor used to stop after three scans (about a minute), so an install that took longer
 * could only end as "安装结果未知" although the glasses were fine.
 */
class ReconnectPolicyTest {
    private var clock = 0L
    private val policy = ReconnectPolicy { clock }

    /** One round as the supervisor runs it: wait, scan for 12 s, find nothing. */
    private fun round() {
        clock += policy.delayMs
        policy.attempted()
        clock += 12_000
    }

    @Test fun aLostLinkIsTriedThreeTimesInAboutAMinute() {
        assertEquals(5_000L, policy.delayMs)
        round()
        assertEquals(10_000L, policy.delayMs)
        round()
        assertEquals(15_000L, policy.delayMs)
        assertFalse(policy.exhausted)
        round()
        assertTrue(policy.exhausted)
        assertEquals(66_000L, clock)
    }

    @Test fun glassesThatInstallFirmwareAreLookedForUntilTheSessionGivesUp() {
        policy.expectAbsence(OTA_REBOOT_WAIT_MS)
        var rounds = 0
        while (!policy.exhausted) {
            round()
            rounds++
            if (rounds >= 2) assertEquals("the pause stays at 15 s from the third scan on", 15_000L, policy.delayMs)
        }
        // It keeps scanning for the whole wait and stops with it, not a minute in.
        assertTrue(clock >= OTA_REBOOT_WAIT_MS)
        assertTrue(clock < OTA_REBOOT_WAIT_MS + 27_000)
        assertTrue(rounds > 30)
    }

    @Test fun aConnectionEndsTheLongWait() {
        policy.expectAbsence(OTA_REBOOT_WAIT_MS)
        repeat(5) { round() }
        assertFalse(policy.exhausted)
        policy.reset()
        // The next lost link is an ordinary one again.
        repeat(3) { round() }
        assertTrue(policy.exhausted)
    }

    @Test fun aCancelledUpdateEndsTheLongWaitAtOnce() {
        policy.expectAbsence(OTA_REBOOT_WAIT_MS)
        repeat(5) { round() }
        assertFalse(policy.exhausted)
        // Nobody waits for the glasses any more: the scans already made are over the normal limit.
        policy.absenceOver()
        assertTrue(policy.exhausted)
    }
}
