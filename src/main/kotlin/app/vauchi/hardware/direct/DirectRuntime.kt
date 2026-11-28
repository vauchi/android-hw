// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.DirectFrame
import app.vauchi.contract.Event
import app.vauchi.hardware.HardwareEventSink
import java.lang.ref.WeakReference

internal class DirectRuntime(
    private val platform: DirectPlatform,
    private val sink: HardwareEventSink,
    private val faults: DirectProcessFault = DirectProcessFault(),
) : AutoCloseable {
    private class Operation {
        var terminal = false
        var cleanupReported = false
        var lease: DirectSession? = null
    }

    private val guard = Any()
    private var current: Operation? = null
    private var closed = false
    private var retiring = 0
    private val cleanupSignal: DirectCleanupSignal = faults
    private var observation: AutoCloseable? = null

    fun execute(command: Command): Boolean {
        if (synchronized(guard) { closed } || command !is Command.DirectSend) return false
        start(command)
        return true
    }

    private fun active(op: Operation) = !closed && current === op && !op.terminal

    private fun start(command: Command.DirectSend) {
        val op = Operation()
        val previous =
            synchronized(guard) {
                if (closed) return
                current.also { current = op }
            }
        release(previous)
        if (faults.isFailed) {
            finish(op, DirectFailure.Cleanup)
            return
        }
        if (synchronized(guard) { retiring != 0 }) {
            finish(op, DirectFailure.Capacity)
            return
        }
        val request =
            try {
                NativeDirectRequest.from(command)
            } catch (_: Exception) {
                finish(op) { Event.HardwareError("direct_invalid_preparation", "Direct") }
                return
            }
        if (!observe(op)) {
            finish(op, if (faults.isFailed) DirectFailure.Cleanup else DirectFailure.Capacity)
            return
        }
        val lease =
            try {
                platform.open(request, callbacks(op), cleanupSignal)
            } catch (_: DirectSessionCleanupException) {
                cleanupSignal.failed()
                finish(op, DirectFailure.Cleanup)
                return
            } catch (_: SecurityException) {
                finish(op, DirectFailure.Denied)
                return
            } catch (_: Exception) {
                finish(op, DirectFailure.Io)
                return
            }
        if (lease == null) {
            finish(op, DirectFailure.Unavailable)
            return
        }
        val adopted =
            synchronized(guard) {
                if (!active(op) || faults.isFailed || retiring != 0) {
                    false
                } else {
                    op.lease = lease
                    true
                }
            }
        if (!adopted) {
            closeLease(lease)
            if (faults.isFailed) notifyCleanup() else finish(op, DirectFailure.Capacity)
            return
        }
        try {
            if (!lease.start()) finish(op, DirectFailure.Io)
        } catch (_: DirectSessionCleanupException) {
            cleanupSignal.failed()
            finish(op, DirectFailure.Cleanup)
        } catch (_: SecurityException) {
            finish(op, DirectFailure.Denied)
        } catch (_: Exception) {
            finish(op, DirectFailure.Io)
        }
    }

    private fun callbacks(op: Operation): DirectCallbacks {
        val owner = WeakReference(this)
        return object : DirectCallbacks {
            override fun received(bytes: ByteArray) {
                owner.get()?.received(op, bytes)
            }

            override fun failed(reason: DirectFailure) {
                owner.get()?.finish(op, reason)
            }
        }
    }

    private fun received(
        op: Operation,
        bytes: ByteArray,
    ) {
        if (synchronized(guard) { !active(op) }) return
        if (bytes.isEmpty() || bytes.size > DirectFrame.MAX_PAYLOAD) {
            finish(op) { Event.HardwareError("direct_invalid_payload", "Direct") }
            return
        }
        val owned = ContractBytes.copyOf(bytes)
        finish(op) { Event.DirectPayloadReceived(owned) }
    }

    private fun finish(
        op: Operation,
        reason: DirectFailure,
    ) {
        if (reason == DirectFailure.Cleanup) cleanupSignal.failed()
        finish(op) {
            when (reason) {
                DirectFailure.Denied -> Event.PermissionDenied("Direct")
                DirectFailure.Unavailable -> Event.HardwareUnavailable("Direct")
                DirectFailure.Capacity -> Event.HardwareError("direct_capacity_exhausted", "Direct")
                DirectFailure.Timeout -> Event.HardwareError("direct_io_timeout", "Direct")
                DirectFailure.Cleanup -> cleanupEvent()
                DirectFailure.Io -> Event.HardwareError("direct_io_failed", "Direct")
            }
        }
    }

    private fun finish(
        op: Operation,
        event: () -> Event,
    ) {
        synchronized(guard) {
            if (!active(op)) return
            op.terminal = true
        }
        release(op)
        publish(op, event)
        unwatchIfIdle()
    }

    private fun cleanupEvent() = Event.HardwareError("direct_cleanup_failed", "Direct")

    private fun publish(
        op: Operation,
        event: () -> Event,
    ) {
        val error =
            try {
                sink.publish {
                    synchronized(guard) {
                        when {
                            closed || current !== op -> {
                                null
                            }

                            !faults.isFailed -> {
                                event()
                            }

                            op.cleanupReported -> {
                                null
                            }

                            else -> {
                                op.cleanupReported = true
                                cleanupEvent()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                DeliveryError.Full
            }
        if (error != null && error != DeliveryError.Inactive) close()
    }

    internal fun notifyCleanup() {
        val op = synchronized(guard) { current?.takeUnless { closed } } ?: return
        val wasActive =
            synchronized(guard) {
                active(op).also { if (it) op.terminal = true }
            }
        if (wasActive) release(op)
        publish(op, ::cleanupEvent)
        unwatchIfIdle()
    }

    private fun observe(op: Operation): Boolean =
        synchronized(guard) {
            if (!active(op)) return@synchronized false
            if (observation != null) return@synchronized true
            observation = faults.watch(this) ?: return@synchronized false
            true
        }

    private fun unwatchIfIdle() {
        val old =
            synchronized(guard) {
                if (!closed && current?.terminal == false) return
                observation.also { observation = null }
            }
        old?.close()
    }

    private fun release(op: Operation?) {
        if (op == null) return
        val lease =
            synchronized(guard) {
                op.terminal = true
                op.lease.also {
                    op.lease = null
                    if (it != null) retiring++
                }
            }
        if (lease != null) closeRetiringLease(lease)
    }

    private fun closeLease(lease: DirectSession?) {
        if (lease == null) return
        synchronized(guard) { retiring++ }
        closeRetiringLease(lease)
    }

    private fun closeRetiringLease(lease: DirectSession) {
        try {
            lease.close()
        } catch (_: Exception) {
            cleanupSignal.failed()
        } finally {
            synchronized(guard) { retiring-- }
        }
    }

    override fun close() {
        val previous =
            synchronized(guard) {
                if (closed) return
                closed = true
                current.also { current = null }
            }
        release(previous)
        unwatchIfIdle()
    }
}
