// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import app.vauchi.contract.BleLinkDirection
import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal class BleCentralRuntime(
    private val platform: BleCentralPlatform,
    private val sink: BleEventSink,
    private val scheduler: BleGattScheduler,
    private val limits: BleCentralLimits = BleCentralLimits(),
) : AutoCloseable {
    private enum class Stage { Connecting, Mtu, Discovering, Subscribing, Ready, Terminal }

    private class Operation(
        val id: String,
    ) {
        val lease = AtomicReference<BleCentralSession?>()
        var profile: NativeBleCentralProfile? = null
        var queue: BleGattQueue? = null
        var stage = Stage.Connecting
        var subscriptions = 0
    }

    private val monitor = Any()
    private var current: Operation? = null
    private var closed = false
    private var poisoned = false

    fun execute(command: Command): Boolean {
        if (synchronized(monitor) { closed }) return false
        when (command) {
            is Command.BleConnect -> {
                start(command)
            }

            is Command.BleWriteCharacteristic -> {
                if (command.direction != BleLinkDirection.Outbound) return false
                target(command.deviceId)?.let { op ->
                    enqueue(op) {
                        val uuid = uuid(command.uuid)
                        BleGattOperation.Write(
                            uuid,
                            NativeBleValues.attributeBytes(command.data),
                            requireNotNull(op.profile!!.writeModes[uuid]),
                        )
                    }
                }
            }

            is Command.BleReadCharacteristic -> {
                if (command.direction != BleLinkDirection.Outbound) return false
                target(command.deviceId)?.let { op -> enqueue(op) { BleGattOperation.Read(uuid(command.uuid)) } }
            }

            is Command.BleDisconnect -> {
                if (command.direction != BleLinkDirection.Outbound) return false
                target(command.deviceId)?.let { op ->
                    if (!release(op)) {
                        poison()
                        publish {
                            synchronized(monitor) {
                                if (!closed && current === op) Event.HardwareError("ble_cleanup_failed", "BLE") else null
                            }
                        }
                    }
                }
            }

            else -> {
                return false
            }
        }
        return true
    }

    private fun active(op: Operation) = !closed && current === op && op.stage != Stage.Terminal

    private fun target(id: String): Operation? =
        synchronized(monitor) { current?.takeIf { active(it) && it.id.equals(id, ignoreCase = true) } }

    private fun start(command: Command.BleConnect) {
        val op = Operation(command.deviceId)
        val previous =
            synchronized(monitor) {
                if (closed) return
                current.also { current = op }
            }
        if (!release(previous)) synchronized(monitor) { poisoned = true }
        if (synchronized(monitor) { poisoned }) {
            fail(op, "ble_cleanup_failed")
            return
        }
        val profile =
            try {
                require(op.id.length in 1..128 && op.id.none(Char::isISOControl) && op.id.toByteArray().size <= 128)
                NativeBleCentralProfile.from(command)
            } catch (_: Exception) {
                fail(op, "ble_invalid_preparation")
                return
            }
        val weak = WeakReference(this)
        val queue =
            BleGattQueue(
                profile.retry,
                limits.pendingOperations,
                limits.pendingBytes,
                scheduler,
                { weak.get()?.perform(op, it) ?: BleGattAdmission.Busy },
                { operation, value -> weak.get()?.completed(op, operation, value) },
                { weak.get()?.queueFailed(op, it) },
            )
        synchronized(monitor) {
            if (!active(op)) {
                queue.close()
                return
            }
            op.profile = profile
            op.queue = queue
            op.subscriptions = profile.subscriptions.size
        }
        if (!queue.enqueue(BleGattOperation.Discover)) return
        for (subscription in profile.subscriptions) {
            if (!queue.enqueue(
                    BleGattOperation.Subscribe(subscription.characteristic, subscription.descriptor, subscription.value()),
                )
            ) {
                return
            }
        }
        val lease =
            try {
                platform.open(op.id, profile, callbacks(op))
            } catch (
                _: BleCentralCleanupException,
            ) {
                poison()
                return
            } catch (_: SecurityException) {
                fail(op, denied = true)
                return
            } catch (_: Exception) {
                fail(op)
                return
            }
        if (lease == null) {
            fail(op, unavailable = true)
            return
        }
        val adopted =
            synchronized(monitor) {
                if (!active(op)) {
                    false
                } else {
                    op.lease.set(lease)
                    true
                }
            }
        if (!adopted) {
            if (!closeLease(lease)) poison()
            return
        }
        native(op) { if (!lease.start()) fail(op, "ble_connect_failed") }
    }

    private fun enqueue(
        op: Operation,
        operation: () -> BleGattOperation,
    ) {
        val request =
            try {
                operation()
            } catch (_: Exception) {
                fail(op, "ble_invalid_operation")
                return
            }
        synchronized(monitor) { if (active(op)) op.queue else null }?.enqueue(request)
    }

    private fun perform(
        op: Operation,
        operation: BleGattOperation,
    ): BleGattAdmission =
        try {
            synchronized(monitor) { if (active(op)) op.lease.get() else null }?.perform(operation) ?: BleGattAdmission.Busy
        } catch (_: BleCentralCleanupException) {
            poison()
            BleGattAdmission.Busy
        }

    private fun connected(
        op: Operation,
        connected: Boolean,
        status: Int,
    ) {
        if (!connected) {
            synchronized(monitor) {
                if (!active(op)) return
                op.stage = Stage.Terminal
            }
            val clean = release(op)
            if (!clean) synchronized(monitor) { poisoned = true }
            publish {
                synchronized(monitor) {
                    if (closed || current !== op) {
                        null
                    } else if (!clean) {
                        Event.HardwareError("ble_cleanup_failed", "BLE")
                    } else {
                        Event.BleDisconnected(op.id, BleLinkDirection.Outbound, "ble_disconnected:$status")
                    }
                }
            }
            return
        }
        val lease =
            synchronized(monitor) {
                if (!active(op) || op.stage != Stage.Connecting) return
                op.stage = Stage.Mtu
                op.lease.get()
            } ?: return
        if (status != 0) {
            fail(op, "ble_connect_failed")
            return
        }
        native(op) { if (!lease.requestMtu(op.profile!!.requestedMtu)) mtu(op, 0, false) }
    }

    private fun mtu(
        op: Operation,
        mtu: Int,
        success: Boolean,
    ) {
        val beginDiscovery =
            synchronized(monitor) {
                if (!active(op) || op.stage == Stage.Connecting) return
                (op.stage == Stage.Mtu).also { if (it) op.stage = Stage.Discovering }
            }
        if (success) {
            if (mtu !in 23..517) {
                fail(op, "ble_invalid_mtu")
                return
            }
            publish { synchronized(monitor) { if (active(op)) Event.BleMtuNegotiated(op.id, mtu.toUInt()) else null } }
        }
        if (beginDiscovery) op.queue?.resume()
    }

    private fun services(
        op: Operation,
        success: Boolean,
    ) {
        val lease =
            synchronized(monitor) {
                if (!active(op) || op.stage != Stage.Discovering) return
                op.lease.get()
            } ?: return
        native(op) { op.queue?.discovered(success, success && lease.isComplete()) }
    }

    private fun completed(
        op: Operation,
        operation: BleGattOperation,
        value: ByteArray?,
    ) {
        val ready =
            synchronized(monitor) {
                if (!active(op)) return
                when (operation) {
                    BleGattOperation.Discover -> {
                        op.stage = Stage.Subscribing
                        op.subscriptions == 0
                    }

                    is BleGattOperation.Subscribe -> {
                        op.subscriptions--
                        op.subscriptions == 0
                    }

                    else -> {
                        false
                    }
                }
            }
        if (ready) {
            publish {
                synchronized(monitor) {
                    if (!active(op) || op.stage != Stage.Subscribing) {
                        null
                    } else {
                        op.stage = Stage.Ready
                        Event.BleGattReady(op.id)
                    }
                }
            }
            publish {
                synchronized(monitor) {
                    if (active(op) &&
                        op.stage == Stage.Ready
                    ) {
                        Event.BleConnected(op.id, BleLinkDirection.Outbound)
                    } else {
                        null
                    }
                }
            }
        }
        if (operation is BleGattOperation.Read && value != null) {
            val owned = ContractBytes.copyOf(value)
            publish {
                synchronized(monitor) {
                    if (active(
                            op,
                        )
                    ) {
                        Event.BleCharacteristicRead(
                            owned,
                            op.id,
                            BleLinkDirection.Outbound,
                            operation.characteristic.toString(),
                        )
                    } else {
                        null
                    }
                }
            }
        }
    }

    private fun notified(
        op: Operation,
        characteristic: UUID,
        value: ByteArray,
    ) {
        if (synchronized(monitor) { !active(op) }) return
        if (value.size > 512 || op.profile!!.subscriptions.none { it.characteristic == characteristic }) {
            fail(op, "ble_invalid_notification")
            return
        }
        val owned = ContractBytes.copyOf(value)
        publish {
            synchronized(monitor) {
                if (active(
                        op,
                    )
                ) {
                    Event.BleCharacteristicNotified(owned, op.id, BleLinkDirection.Outbound, characteristic.toString())
                } else {
                    null
                }
            }
        }
    }

    private fun queueFailed(
        op: Operation,
        reason: BleGattFailure,
    ) {
        when (reason) {
            BleGattFailure.Cleanup -> poison()
            BleGattFailure.Denied -> fail(op, denied = true)
            BleGattFailure.Capacity -> fail(op, "ble_operation_capacity_exhausted")
            BleGattFailure.IncompleteDiscovery -> fail(op, "ble_incomplete_discovery")
            BleGattFailure.RetryExhausted -> fail(op, "ble_operation_retry_exhausted")
            else -> fail(op, "ble_operation_failed")
        }
    }

    private fun native(
        op: Operation,
        action: () -> Unit,
    ) {
        try {
            action()
        } catch (
            _: BleCentralCleanupException,
        ) {
            poison()
        } catch (_: SecurityException) {
            fail(op, denied = true)
        } catch (_: Exception) {
            fail(op)
        }
    }

    private fun publish(event: () -> Event?) {
        val error =
            try {
                sink.publish(event)
            } catch (_: Exception) {
                DeliveryError.Full
            }
        if (error != null && error != DeliveryError.Inactive) close()
    }

    private fun fail(
        op: Operation,
        code: String = "ble_io_failed",
        denied: Boolean = false,
        unavailable: Boolean = false,
    ) {
        synchronized(monitor) {
            if (!active(op)) return
            op.stage = Stage.Terminal
        }
        val clean = release(op)
        if (!clean) synchronized(monitor) { poisoned = true }
        val event =
            when {
                !clean -> Event.HardwareError("ble_cleanup_failed", "BLE")
                denied -> Event.PermissionDenied("BLE")
                unavailable -> Event.HardwareUnavailable("BLE")
                else -> Event.HardwareError(code, "BLE")
            }
        publish { synchronized(monitor) { if (!closed && current === op) event else null } }
    }

    private fun poison() {
        val op =
            synchronized(monitor) {
                poisoned = true
                current
            }
        if (op != null) fail(op, "ble_cleanup_failed")
    }

    private fun release(op: Operation?): Boolean {
        if (op == null) return true
        val (queue, lease) =
            synchronized(monitor) {
                op.stage = Stage.Terminal
                op.queue.also { op.queue = null } to op.lease.getAndSet(null)
            }
        var clean = true
        try {
            queue?.close()
        } catch (_: Exception) {
            clean = false
        }
        return closeLease(lease) && clean
    }

    override fun close() {
        val previous =
            synchronized(monitor) {
                if (closed) return
                closed = true
                current.also { current = null }
            }
        if (!release(previous)) synchronized(monitor) { poisoned = true }
    }

    private fun callbacks(op: Operation): BleCentralCallbacks {
        val weak = WeakReference(this)
        return object : BleCentralCallbacks {
            private fun dispatch(action: (BleCentralRuntime) -> Unit) {
                val runtime = weak.get()
                if (runtime != null) {
                    action(runtime)
                } else {
                    try {
                        op.queue?.close()
                    } catch (_: Exception) {
                    }
                    closeLease(op.lease.getAndSet(null))
                }
            }

            override fun connectionChanged(
                connected: Boolean,
                status: Int,
            ) = dispatch { it.connected(op, connected, status) }

            override fun mtuChanged(
                mtu: Int,
                success: Boolean,
            ) = dispatch { it.mtu(op, mtu, success) }

            override fun servicesDiscovered(success: Boolean) = dispatch { it.services(op, success) }

            override fun written(
                characteristic: UUID,
                success: Boolean,
            ) = dispatch { op.queue?.written(characteristic, success) }

            override fun read(
                characteristic: UUID,
                success: Boolean,
                value: ByteArray?,
            ) = dispatch { op.queue?.read(characteristic, success, value) }

            override fun descriptorWritten(
                characteristic: UUID,
                descriptor: UUID,
                success: Boolean,
            ) = dispatch { op.queue?.descriptorWritten(characteristic, descriptor, success) }

            override fun notified(
                characteristic: UUID,
                value: ByteArray,
            ) = dispatch { it.notified(op, characteristic, value) }

            override fun failure(reason: BleCentralFailure) =
                dispatch {
                    when (reason) {
                        BleCentralFailure.Denied -> it.fail(op, denied = true)
                        BleCentralFailure.Unavailable -> it.fail(op, unavailable = true)
                        BleCentralFailure.Io -> it.fail(op)
                        BleCentralFailure.Capacity -> it.fail(op, "ble_callback_queue_full")
                    }
                }
        }
    }

    private companion object {
        fun uuid(value: String): UUID = UUID.fromString(value).also { require(value.length == 36 && it.toString().equals(value, true)) }

        fun closeLease(lease: BleCentralSession?): Boolean =
            try {
                lease?.close()
                true
            } catch (_: Exception) {
                false
            }
    }
}
