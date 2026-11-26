// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.content.Context
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.audio.AndroidAudioPort
import app.vauchi.hardware.ble.AndroidBleScanPort
import app.vauchi.hardware.camera.CameraController
import app.vauchi.hardware.camera.CameraPort
import app.vauchi.hardware.location.AndroidLocationPort
import app.vauchi.hardware.motion.AndroidMotionPort
import app.vauchi.hardware.nfc.AndroidNfcPort
import app.vauchi.hardware.nfc.NfcReaderHost
import app.vauchi.hardware.storage.AndroidRestorableStatePort
import app.vauchi.hardware.wakeup.AndroidWakeupPort
import java.util.concurrent.Executor

/**
 * [eventsExecutor] serializes callbacks with the host's command execution and close.
 * [onEvent] admits observations to the host-owned bounded inbox, not Core dispatch.
 * Refusing admission terminates native work; the host retains recovery policy.
 */
class AndroidHardwareExecutor(
    context: Context,
    cameraPort: CameraPort,
    private val eventsExecutor: Executor,
    readerHost: NfcReaderHost? = null,
    private val onEvent: (Event) -> Boolean,
) : AutoCloseable {
    private val guard = Any()
    private var closed = false
    private val camera = CameraController(cameraPort, ::enqueue)
    private val wakeup = AndroidWakeupPort(::enqueue)
    private val motion = AndroidMotionPort(context, ::enqueue)
    private val ble = AndroidBleScanPort(context, ::deliver, eventsExecutor)
    private val audio = AndroidAudioPort(context, ::deliver, eventsExecutor)
    private val nfc = AndroidNfcPort(context, ::deliver, readerHost, eventsExecutor)
    private val state = AndroidRestorableStatePort(context, ::enqueue)
    private val location = AndroidLocationPort(context, ::enqueue)
    private var locationLease: AutoCloseable? = null

    fun readRestorableState(): String? = synchronized(guard) { if (closed) null else state.read() }

    fun execute(command: Command): Boolean =
        synchronized(guard) {
            if (closed) return false
            if (command is Command.LocationRequest) {
                val previous = locationLease
                locationLease = null
                release(previous)
                if (!closed) locationLease = location.request(command, ::enqueue)
                return true
            }
            camera.execute(command) || wakeup.execute(command) || motion.execute(command) ||
                ble.execute(command) || audio.execute(command) || nfc.execute(command) || state.execute(command)
        }

    override fun close() {
        val location =
            synchronized(guard) {
                if (closed) return
                closed = true
                locationLease.also { locationLease = null }
            }
        listOfNotNull(location, camera, wakeup, motion, ble, audio, nfc).forEach(::release)
    }

    private fun enqueue(event: Event) {
        if (synchronized(guard) { closed }) return
        try {
            eventsExecutor.execute { deliver(event) }
        } catch (_: Exception) {
            close()
        }
    }

    private fun deliver(event: Event) {
        val accepted =
            synchronized(guard) {
                if (closed) return
                try {
                    onEvent(event)
                } catch (_: Exception) {
                    false
                }
            }
        if (!accepted) close()
    }

    private fun release(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (_: Exception) {
            enqueue(Event.HardwareError("release_failed", "hardware"))
        }
    }
}
