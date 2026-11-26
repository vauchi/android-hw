// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.Event

data class CameraRequest(
    val previewId: String,
    val purpose: CameraPurpose,
    val useFront: Boolean,
) {
    override fun toString(): String = "CameraRequest"
}

fun interface CameraPort {
    fun open(
        request: CameraRequest,
        emit: (Event) -> Unit,
    ): AutoCloseable
}

class CameraController(
    private val port: CameraPort,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    private class Capture(
        val request: CameraRequest,
    ) {
        var finished = false
        var lease: AutoCloseable? = null
    }

    private data class Change(
        val previous: Capture?,
        val next: Capture?,
    )

    private val monitor = Any()
    private var current: Capture? = null
    private var useFront = false
    private var closed = false

    fun execute(command: Command): Boolean {
        val change =
            synchronized(monitor) {
                if (closed) return false
                when (command) {
                    is Command.CameraCapture -> {
                        replace(CameraRequest(command.previewId, command.purpose, useFront))
                    }

                    is Command.CameraStop -> {
                        if (current?.request?.previewId == command.previewId) replace(null) else Change(null, null)
                    }

                    is Command.SwitchCamera -> {
                        if (useFront == command.useFront) {
                            Change(null, null)
                        } else {
                            useFront = command.useFront
                            current?.request?.let { replace(it.copy(useFront = useFront)) } ?: Change(null, null)
                        }
                    }

                    else -> {
                        return false
                    }
                }
            }
        release(change.previous)
        change.next?.let(::open)
        return true
    }

    private fun replace(request: CameraRequest?): Change {
        val previous = current
        previous?.finished = true
        val next = request?.let(::Capture)
        current = next
        return Change(previous, next)
    }

    private fun open(capture: Capture) {
        if (synchronized(monitor) { current !== capture || capture.finished }) return
        val lease =
            try {
                port.open(capture.request) { event -> report(capture, event) }
            } catch (_: Exception) {
                report(capture, Event.HardwareError(error = "open_failed", transport = "camera"))
                return
            }
        val retained =
            synchronized(monitor) {
                if (current === capture && !capture.finished) {
                    capture.lease = lease
                    true
                } else {
                    false
                }
            }
        if (!retained) closeLease(lease)
    }

    private fun report(
        capture: Capture,
        event: Event,
    ) {
        val terminal =
            when (event) {
                is Event.QrScanned, is Event.ImageReceived, Event.ImagePickCancelled -> true
                is Event.PermissionDenied -> event.transport == "camera"
                is Event.HardwareUnavailable -> event.transport == "camera"
                is Event.HardwareError -> event.transport == "camera"
                else -> false
            }
        synchronized(monitor) {
            if (current !== capture || capture.finished) return
            if (terminal) replace(null)
        }
        if (terminal) release(capture)
        onEvent(event)
    }

    private fun release(capture: Capture?) {
        val lease =
            synchronized(monitor) {
                capture?.lease.also { capture?.lease = null }
            }
        lease?.let(::closeLease)
    }

    private fun closeLease(lease: AutoCloseable) {
        try {
            lease.close()
        } catch (_: Exception) {
            onEvent(Event.HardwareError(error = "release_failed", transport = "camera"))
        }
    }

    override fun close() {
        val change =
            synchronized(monitor) {
                closed = true
                replace(null)
            }
        release(change.previous)
    }
}
