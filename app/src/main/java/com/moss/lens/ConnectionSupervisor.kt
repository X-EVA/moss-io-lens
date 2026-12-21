// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import android.os.Handler
import android.os.SystemClock

/**
 * When the supervisor looks for lost glasses again, and when it stops looking.
 *
 * Normally three scans, 5 / 10 / 15 s apart (about a minute in all with the 12 s scans). While
 * the glasses are known to be away for a while — they install firmware and reboot — it keeps
 * looking until that time is over, because nobody else will: the update session waits for the
 * reconnect and the user is told not to touch anything.
 */
internal class ReconnectPolicy(private val now: () -> Long) {
    companion object {
        const val ATTEMPTS = 3
        const val STEP_MS = 5_000L
    }

    var attempts = 0; private set
    private var absentUntil = 0L

    /** The glasses are expected back within [durationMs]; scans go on until then. */
    fun expectAbsence(durationMs: Long) { absentUntil = now() + durationMs }

    /** The reason for the long wait is gone (the update was cancelled): the normal limit applies again. */
    fun absenceOver() { absentUntil = 0L }

    /** Connected again, or the user took over: back to the normal three attempts. */
    fun reset() { attempts = 0; absentUntil = 0L }

    fun attempted() { attempts++ }

    val exhausted: Boolean get() = attempts >= ATTEMPTS && now() >= absentUntil

    /** The pause before the next scan: 5, 10, then 15 s for every further one. */
    val delayMs: Long get() = STEP_MS * minOf(attempts + 1, ATTEMPTS)
}

/** Owns transport retries; it never starts a glasses page. */
internal class ConnectionSupervisor(
    context: Context,
    private val main: Handler,
    private val changed: (LinkState) -> Unit,
    private val discovered: (RayneoConnection.Device) -> Unit,
    private val received: (ProtocolCodec.Frame, String) -> Unit,
    private val report: (String) -> Unit,
) : RayneoConnection.Listener {
    val transport = RayneoConnection(context, this)
    var state = LinkState(); private set
    private var target: RayneoConnection.Device? = null
    private val policy = ReconnectPolicy { SystemClock.elapsedRealtime() }
    private var retrying = false
    private var retryScanning = false
    private var starting = false
    private var bleOnly = false
    private val retry = Runnable {
        if (!retrying || target == null) return@Runnable
        // The wait for rebooting glasses can run out between two scans.
        if (policy.exhausted) { giveUp(); return@Runnable }
        policy.attempted(); retryScanning = true
        runCatching { transport.scan() }.onFailure {
            retryScanning = false
            report(it.message ?: "重连扫描失败")
            scheduleRetry()
        }
    }

    fun scan() { cancelRetries(); transport.scan() }
    fun connect(device: RayneoConnection.Device, diagnostic: Boolean) {
        cancelRetries(); bleOnly = diagnostic
        if (!diagnostic) target = device
        starting = true
        try { transport.connect(device, diagnostic) } finally { starting = false }
    }
    fun cancelRetries() { target = null; retrying = false; retryScanning = false; policy.reset(); main.removeCallbacks(retry) }

    /**
     * The glasses are about to be away for up to [durationMs] (a firmware install and reboot).
     * Until then a lost link is retried without the three-attempt limit; a successful connection
     * or anything the user starts ends it.
     */
    fun expectAbsence(durationMs: Long) = policy.expectAbsence(durationMs)

    /** Nobody waits for these glasses any more; a retry in progress ends with the normal limit. */
    fun absenceOver() = policy.absenceOver()
    fun disconnect() { cancelRetries(); transport.disconnect() }
    fun close() { cancelRetries(); transport.close() }

    override fun onDevice(device: RayneoConnection.Device) {
        discovered(device)
        val expected = target ?: return
        if (retryScanning && (device.bluetooth.address == expected.bluetooth.address ||
                expected.classicAddress != null && device.classicAddress == expected.classicAddress)) {
            retryScanning = false; starting = true
            val result = runCatching { transport.connect(device, false) }
            if (result.isFailure) {
                transport.disconnect()
                report(result.exceptionOrNull()?.message ?: "重连失败")
            }
            starting = false
            if (result.isFailure) scheduleRetry()
        }
    }
    override fun onState(text: String, ready: Boolean, busy: Boolean) {
        val wasReady = state.phase == LinkPhase.FULL
        val phase = when {
            ready -> if (bleOnly) LinkPhase.BLE_ONLY else LinkPhase.FULL
            busy -> if (text.startsWith("正在扫描")) LinkPhase.SCANNING else LinkPhase.CONNECTING
            else -> LinkPhase.DISCONNECTED
        }
        state = LinkState(phase, text)
        changed(state)
        if (ready) {
            retrying = false; retryScanning = false; policy.reset(); main.removeCallbacks(retry)
            target = target?.copy(classicAddress = transport.resolvedClassicAddress ?: target?.classicAddress)
        } else if (!starting && target != null && (wasReady || retrying)) {
            retrying = true
            if (!busy) scheduleRetry()
        }
    }
    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        if (!retrying || target == null) return
        if (policy.exhausted) giveUp()
        else {
            state = LinkState(LinkPhase.RETRY_WAIT, "连接中断，等待第 ${policy.attempts + 1} 次重连")
            changed(state)
            main.postDelayed(retry, policy.delayMs)
        }
    }
    private fun giveUp() {
        retrying = false; retryScanning = false
        state = LinkState(LinkPhase.DISCONNECTED, "自动重连已尝试 ${policy.attempts} 次，请检查蓝牙后重新连接")
        changed(state)
    }
    override fun onFrame(frame: ProtocolCodec.Frame, source: String) = received(frame, source)
    override fun onLog(text: String) = report(text)
}
