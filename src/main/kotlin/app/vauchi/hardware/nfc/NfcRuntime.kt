// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.Event
import java.util.concurrent.Executor

internal class NfcRuntime(
    private val platform: NfcPlatform,
    private val eventsExecutor: Executor,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    private class Operation {
        var lease: NfcSession? = null
        var terminal = false
    }

    private val monitor = Any()
    private var current: Operation? = null
    private var closed = false

    fun execute(command: Command): Boolean {
        if (synchronized(monitor) { closed }) return false
        when (command) {
            is Command.NfcActivate -> activate(command.apdus)
            is Command.NfcSendApdu -> send(command.apdus)
            Command.NfcDeactivate -> deactivate()
            else -> return false
        }
        return true
    }

    private fun activate(frames: List<List<UByte>>) {
        val operation = Operation()
        val previous =
            synchronized(monitor) {
                if (closed) return
                current.also { current = operation }
            }
        if (!release(previous)) {
            fail(operation, NfcFailure.Cleanup)
            return
        }
        val owned = snapshot(operation, frames, allowEmpty = true) ?: return
        try {
            val lease = platform.session({ bytes -> receive(operation, bytes) }, { failure -> fail(operation, failure) })
            val accepted =
                synchronized(monitor) {
                    if (closed || current !== operation || operation.terminal) {
                        false
                    } else {
                        operation.lease = lease
                        true
                    }
                }
            if (accepted) lease.start(owned) else lease.close()
        } catch (_: SecurityException) {
            fail(operation, NfcFailure.Denied)
        } catch (_: Exception) {
            fail(operation, NfcFailure.Io)
        }
    }

    private fun send(frames: List<List<UByte>>) {
        val operation =
            synchronized(monitor) {
                if (closed) return
                current ?: Operation().also { current = it }
            }
        val owned = snapshot(operation, frames, allowEmpty = false) ?: return
        val lease = synchronized(monitor) { operation.lease.takeUnless { operation.terminal } }
        if (lease == null) {
            fail(operation, NfcFailure.Unavailable)
            return
        }
        try {
            lease.send(owned)
        } catch (_: SecurityException) {
            fail(operation, NfcFailure.Denied)
        } catch (_: Exception) {
            fail(operation, NfcFailure.Io)
        }
    }

    private fun snapshot(
        operation: Operation,
        frames: List<List<UByte>>,
        allowEmpty: Boolean,
    ): List<ByteArray>? {
        if ((!allowEmpty && frames.isEmpty()) || frames.size > 1024 ||
            frames.any { it.isEmpty() || it.size > 65544 } || frames.sumOf { it.size.toLong() } > 1024 * 1024
        ) {
            fail(operation, NfcFailure.InvalidFrame)
            return null
        }
        return frames.map { frame -> ByteArray(frame.size) { frame[it].toByte() } }
    }

    private fun receive(
        operation: Operation,
        bytes: ByteArray,
    ) {
        if (bytes.size > 65544) {
            fail(operation, NfcFailure.InvalidFrame)
            return
        }
        val event = Event.NfcApduReceived(ContractBytes.copyOf(bytes))
        eventsExecutor.execute {
            synchronized(monitor) {
                if (!closed && current === operation && !operation.terminal) onEvent(event)
            }
        }
    }

    private fun fail(
        operation: Operation,
        failure: NfcFailure,
    ) {
        synchronized(monitor) {
            if (closed || current !== operation || operation.terminal) return
            operation.terminal = true
        }
        val released = release(operation)
        val event =
            when (if (released) failure else NfcFailure.Cleanup) {
                NfcFailure.Denied -> Event.PermissionDenied("nfc")
                NfcFailure.Unavailable -> Event.HardwareUnavailable("nfc")
                NfcFailure.Io -> Event.HardwareError(error = "nfc_io_failed", transport = "nfc")
                NfcFailure.InvalidFrame -> Event.HardwareError(error = "nfc_invalid_frame", transport = "nfc")
                NfcFailure.Cleanup -> Event.HardwareError(error = "nfc_cleanup_failed", transport = "nfc")
            }
        eventsExecutor.execute {
            synchronized(monitor) { if (!closed && current === operation) onEvent(event) }
        }
    }

    private fun release(operation: Operation?): Boolean {
        val lease = synchronized(monitor) { operation?.lease?.also { operation.lease = null } }
        return try {
            lease?.close()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun deactivate() {
        val previous = synchronized(monitor) { current.also { current = null } }
        if (release(previous)) return
        val diagnostic =
            synchronized(monitor) {
                if (closed || current != null) return
                Operation().also { current = it }
            }
        fail(diagnostic, NfcFailure.Cleanup)
    }

    override fun close() {
        val previous =
            synchronized(monitor) {
                if (closed) return
                closed = true
                current.also { current = null }
            }
        release(previous)
    }
}
