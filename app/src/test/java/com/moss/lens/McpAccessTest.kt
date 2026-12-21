// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the MCP port refuses, and what an outside firmware push needs from the user first. */
class McpAccessTest {
    private var clock = 1_000L
    private val consent = FirmwareConsent { clock }
    private val sha = BuiltinFirmware.SHA256
    private val other = "0".repeat(64)

    @Test fun toolsOfTheInAppAgentAreRefusedByName() {
        // docs/TOOLS.md: toolbox_* "只属于 App 内 Agent，不通过 MCP 暴露".
        for (name in listOf("toolbox_create", "toolbox_install", "toolbox_item_add", "timer_start", "timer_stop")) {
            assertTrue(name, McpAccess.refusal(name)!!.contains("EXTERNAL_DISABLED"))
        }
        for (name in listOf("firmware_status", "todo_local_add", "display_line", "memory_search")) {
            assertNull(name, McpAccess.refusal(name))
        }
    }

    @Test fun anOutsidePushWithoutTheUsersGoAheadIsRefused() {
        val error = assertThrows(IllegalStateException::class.java) { consent.bind(sha) }
        assertTrue(error.message!!.startsWith("FIRMWARE_CONFIRM_REQUIRED"))
        assertEquals(0L, consent.remainingMs())
    }

    @Test fun theGoAheadCoversThePackageTheUserPickedAndNoOther() {
        consent.allow(sha.uppercase())
        // The caller may leave the hash out: the push is then bound to what the user approved.
        assertEquals(sha, consent.bind(""))
        assertEquals(sha, consent.bind(sha))
        val error = assertThrows(IllegalStateException::class.java) { consent.bind(other) }
        assertTrue(error.message!!.startsWith("FIRMWARE_CONFIRM_MISMATCH"))
        // A refused call does not use the approval up.
        assertEquals(sha, consent.approved())
    }

    @Test fun theGoAheadIsGoodForTenMinutesAndForOnePush() {
        consent.allow(sha)
        clock += FirmwareConsent.VALID_MS - 1
        assertEquals(1L, consent.remainingMs())
        assertEquals(sha, consent.bind(sha))
        clock += 1
        assertNull(consent.approved())
        assertThrows(IllegalStateException::class.java) { consent.bind(sha) }

    }

    @Test fun aPushThatStartedUsesTheGoAheadUp() {
        // Refused: the push is not even attempted.
        var attempts = 0
        assertThrows(IllegalStateException::class.java) { consent.spend(sha) { attempts++; true } }
        assertEquals(0, attempts)

        consent.allow(sha)
        assertThrows(IllegalStateException::class.java) { consent.spend(other) { attempts++; true } }
        assertEquals(0, attempts)
        // Another firmware operation is running, so the push does not start: the approval stays.
        assertFalse(consent.spend(sha) { attempts++; false })
        assertEquals(sha, consent.approved())
        // The push starts, bound to the approved package even when the caller named none.
        var pushed = ""
        assertTrue(consent.spend("") { attempts++; pushed = it; true })
        assertEquals(sha, pushed)
        assertNull(consent.approved())
        // One push only.
        assertThrows(IllegalStateException::class.java) { consent.spend(sha) { attempts++; true } }
        assertEquals(2, attempts)
    }

    @Test fun onlyAWholeHashCanBeApproved() {
        assertThrows(IllegalArgumentException::class.java) { consent.allow("24e898f0") }
        assertThrows(IllegalArgumentException::class.java) { consent.allow("z".repeat(64)) }
        assertNull(consent.approved())
    }
}
