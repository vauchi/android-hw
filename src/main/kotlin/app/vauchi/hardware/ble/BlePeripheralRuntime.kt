// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattCharacteristic
import app.vauchi.contract.BleLinkDirection
import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

internal class BlePeripheralRuntime(
    private val platform: BlePeripheralPlatform,
    private val sink: BlePeripheralEventSink,
    private val limits: BlePeripheralLimits = BlePeripheralLimits(),
) : AutoCloseable {
    private class Peer(
        val id: String,
        conditions: Int,
    ) {
        val observed = BooleanArray(conditions)
        var disconnecting = false
    }

    private class Write(
        val peer: Peer,
        val uuid: UUID,
        val data: ByteArray,
        val confirm: Boolean,
    ) {
        var retired = false
    }

    private class Operation {
        val lease = AtomicReference<BlePeripheralSession?>()
        var profile: NativeBlePeripheralProfile? = null
        var terminal = false
        var advertising = false
        val peers = mutableMapOf<String, Peer>()
        val writes = ArrayDeque<Write>()
        val retiredCompletions = mutableMapOf<String, Write>()
        var pendingBytes = 0
        var inFlight: Write? = null
        var pumping = false
    }

    private val monitor = Any()
    private var current: Operation? = null
    private var closed = false
    private var poisoned = false

    fun execute(command: Command): Boolean {
        if (synchronized(monitor) { closed }) return false
        when (command) {
            is Command.BleStartAdvertising -> {
                start(command)
            }

            Command.BleStopAdvertising -> {
                stop()
            }

            is Command.BleWriteCharacteristic -> {
                if (command.direction != BleLinkDirection.Inbound) return false
                write(command)
            }

            is Command.BleDisconnect -> {
                if (command.direction != BleLinkDirection.Inbound) return false
                disconnect(command.deviceId)
            }

            else -> {
                return false
            }
        }
        return true
    }

    private fun active(op: Operation): Boolean = !closed && current === op && !op.terminal

    private fun peer(
        op: Operation,
        id: String,
    ): Peer? = op.peers.values.firstOrNull { it.id.equals(id, ignoreCase = true) }

    private fun start(command: Command.BleStartAdvertising) {
        val op = Operation()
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
                NativeBlePeripheralProfile.from(command)
            } catch (_: Exception) {
                fail(op, "ble_invalid_preparation")
                return
            }
        synchronized(monitor) {
            if (!active(op)) return
            op.profile = profile
        }
        val lease =
            try {
                platform.open(profile, callbacks(op))
            } catch (_: BlePeripheralCleanupException) {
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
        try {
            if (!lease.start()) fail(op, "ble_service_registration_failed")
        } catch (_: SecurityException) {
            fail(op, denied = true)
        } catch (_: Exception) {
            fail(op)
        }
    }

    private fun serviceAdded(
        op: Operation,
        success: Boolean,
    ) {
        if (!success) {
            fail(op, "ble_service_registration_failed")
            return
        }
        val lease =
            synchronized(monitor) {
                if (!active(op) || op.advertising) return
                op.advertising = true
                op.lease.get()
            }
        if (lease == null) {
            fail(op, "ble_service_registration_failed")
            return
        }
        try {
            lease.advertise()
        } catch (_: SecurityException) {
            fail(op, denied = true)
        } catch (_: Exception) {
            fail(op)
        }
    }

    private fun connected(
        op: Operation,
        id: String,
    ) {
        if (!validId(id)) {
            fail(op, "ble_invalid_peer")
            return
        }
        var capacity = false
        var connected: Peer? = null
        publish {
            synchronized(monitor) {
                if (!active(op)) return@synchronized null
                val existing = peer(op, id)
                if (existing?.disconnecting == true) return@synchronized null
                if (existing == null && op.peers.size == limits.peers) {
                    capacity = true
                    return@synchronized null
                }
                val found = existing ?: Peer(id, op.profile!!.readiness.size).also { op.peers[id] = it }
                connected = found
                Event.BleConnected(deviceId = found.id, direction = BleLinkDirection.Inbound)
            }
        }
        if (capacity) {
            fail(op, "ble_peer_capacity_exhausted")
            return
        }
        val found = connected ?: return
        if (found.observed.isEmpty()) {
            publish {
                synchronized(monitor) {
                    if (livePeer(op, found)) Event.BleGattReady(deviceId = found.id) else null
                }
            }
        }
    }

    private fun livePeer(
        op: Operation,
        found: Peer,
    ): Boolean = active(op) && op.peers[found.id] === found && !found.disconnecting

    private fun received(
        op: Operation,
        id: String,
        uuid: UUID,
        value: ByteArray,
    ) {
        val found = synchronized(monitor) { if (active(op)) peer(op, id)?.takeUnless { it.disconnecting } else null } ?: return
        if (value.size > 512) {
            fail(op, "ble_invalid_frame")
            return
        }
        val owned = ContractBytes.copyOf(value)
        var invalid = false
        publish {
            synchronized(monitor) {
                if (!livePeer(op, found)) return@synchronized null
                if (op.profile!!.initialCharacteristicValue(uuid) == null) {
                    invalid = true
                    null
                } else {
                    Event.BleCharacteristicNotified(
                        deviceId = found.id,
                        direction = BleLinkDirection.Inbound,
                        uuid = uuid.toString(),
                        data = owned,
                    )
                }
            }
        }
        if (invalid) fail(op, "ble_invalid_attribute")
    }

    private fun descriptorWritten(
        op: Operation,
        id: String,
        characteristic: UUID,
        descriptor: UUID,
        value: ByteArray,
    ) {
        val found = synchronized(monitor) { if (active(op)) peer(op, id)?.takeUnless { it.disconnecting } else null } ?: return
        if (value.size > 512) {
            fail(op, "ble_invalid_frame")
            return
        }
        val owned = value.copyOf()
        publish {
            synchronized(monitor) {
                if (!livePeer(op, found)) return@synchronized null
                var matched = false
                op.profile!!.readiness.forEachIndexed { index, condition ->
                    if (condition.matches(characteristic, descriptor, owned)) {
                        found.observed[index] = true
                        matched = true
                    }
                }
                if (matched && found.observed.all { it }) Event.BleGattReady(deviceId = found.id) else null
            }
        }
    }

    private fun mtuChanged(
        op: Operation,
        id: String,
        mtu: Int,
    ) {
        val found = synchronized(monitor) { if (active(op)) peer(op, id)?.takeUnless { it.disconnecting } else null } ?: return
        if (mtu !in 23..517) {
            fail(op, "ble_invalid_mtu")
            return
        }
        publish {
            synchronized(monitor) {
                if (livePeer(op, found)) Event.BleMtuNegotiated(deviceId = found.id, mtu = mtu.toUInt()) else null
            }
        }
    }

    private fun write(command: Command.BleWriteCharacteristic) {
        val op =
            synchronized(monitor) { current } ?: run {
                unavailable()
                return
            }
        if (synchronized(monitor) { !active(op) }) return
        val data: ByteArray
        val uuid: UUID
        try {
            val size = command.data.size
            require(size in 0..512)
            val owned = ArrayList<Byte>(size)
            for (byte in command.data) {
                require(owned.size < 512)
                owned.add(byte.toByte())
            }
            data = owned.toByteArray()
            require(command.uuid.length == 36)
            uuid = UUID.fromString(command.uuid)
            require(uuid.toString().equals(command.uuid, ignoreCase = true))
        } catch (_: Exception) {
            fail(op, "ble_invalid_frame")
            return
        }
        var failure: String? = null
        synchronized(monitor) {
            if (!active(op)) return
            val found = peer(op, command.deviceId)
            if (found?.disconnecting == true) return
            val native = op.profile!!.service.getCharacteristic(uuid)
            val notify = native != null && native.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
            val indicate = native != null && native.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
            when {
                found == null -> {
                    failure = "ble_peer_unavailable"
                }

                op.retiredCompletions.keys.any { it.equals(found.id, ignoreCase = true) } -> {
                    failure = "ble_notification_completion_uncertain"
                }

                notify == indicate -> {
                    failure = "ble_notification_mode_unavailable"
                }

                op.writes.size + op.retiredCompletions.size + (if (op.inFlight == null) 0 else 1) >= limits.pendingWrites ||
                    op.pendingBytes + data.size > limits.pendingBytes -> {
                    failure = "ble_write_queue_full"
                }

                else -> {
                    op.writes.addLast(Write(found, uuid, data, indicate))
                    op.pendingBytes += data.size
                }
            }
        }
        if (failure != null) fail(op, failure!!) else pump(op)
    }

    private fun pump(op: Operation) {
        synchronized(monitor) {
            if (!active(op) || op.pumping) return
            op.pumping = true
        }
        while (true) {
            val work =
                synchronized(monitor) {
                    if (!active(op) || op.inFlight != null || op.writes.isEmpty()) {
                        op.pumping = false
                        return
                    }
                    op.writes.removeFirst().also { op.inFlight = it }
                }
            try {
                val lease = op.lease.get()
                if (lease == null || !lease.notifyCharacteristic(work.peer.id, work.uuid, work.data, work.confirm)) {
                    fail(op, "ble_notification_failed")
                }
            } catch (_: SecurityException) {
                fail(op, denied = true)
            } catch (_: Exception) {
                fail(op)
            }
        }
    }

    private fun notificationSent(
        op: Operation,
        id: String,
        success: Boolean,
    ) {
        val failed =
            synchronized(monitor) {
                if (!active(op)) return
                val retired = op.retiredCompletions.values.firstOrNull { it.peer.id.equals(id, ignoreCase = true) }
                if (retired != null) {
                    op.retiredCompletions.remove(retired.peer.id)
                    op.pendingBytes -= retired.data.size
                    return@synchronized false
                }
                val sent = op.inFlight?.takeIf { it.peer.id.equals(id, ignoreCase = true) } ?: return
                op.inFlight = null
                op.pendingBytes -= sent.data.size
                !success && !sent.retired
            }
        if (failed) fail(op, "ble_notification_failed") else pump(op)
    }

    private fun retire(
        op: Operation,
        found: Peer,
    ) {
        found.disconnecting = true
        val iterator = op.writes.iterator()
        while (iterator.hasNext()) {
            val work = iterator.next()
            if (work.peer === found) {
                op.pendingBytes -= work.data.size
                iterator.remove()
            }
        }
        op.inFlight?.takeIf { it.peer === found }?.retired = true
    }

    private fun disconnect(id: String) {
        val op = synchronized(monitor) { current } ?: return
        val found =
            synchronized(monitor) {
                if (!active(op)) return
                peer(op, id)?.also { retire(op, it) }
            } ?: return
        try {
            op.lease.get()?.disconnect(found.id)
        } catch (_: SecurityException) {
            fail(op, denied = true)
        } catch (_: Exception) {
            fail(op)
        }
    }

    private fun disconnected(
        op: Operation,
        id: String,
        status: Int,
    ) {
        val found = synchronized(monitor) { if (active(op)) peer(op, id) else null } ?: return
        var retirementFull = false
        publish {
            synchronized(monitor) {
                if (!active(op) || op.peers[found.id] !== found) return@synchronized null
                retire(op, found)
                val sent = op.inFlight?.takeIf { it.peer === found }
                if (sent != null) {
                    if (op.retiredCompletions.size == limits.peers) {
                        retirementFull = true
                    } else {
                        // Native completions have only an address, so reuse must wait
                        // for that completion; disconnected peers must not stall others.
                        op.retiredCompletions[found.id] = sent
                        op.inFlight = null
                    }
                }
                op.peers.remove(found.id)
                Event.BleDisconnected(deviceId = found.id, direction = BleLinkDirection.Inbound, reason = "central disconnected: $status")
            }
        }
        if (retirementFull) fail(op, "ble_notification_retirement_full") else pump(op)
    }

    private fun publish(event: () -> Event?) {
        val result =
            try {
                sink.publish(event)
            } catch (_: Exception) {
                DeliveryError.Full
            }
        if (result != null && result != DeliveryError.Inactive) close()
    }

    private fun fail(
        op: Operation,
        code: String = "ble_io_failed",
        denied: Boolean = false,
        unavailable: Boolean = false,
    ) {
        synchronized(monitor) {
            if (!active(op)) return
            op.terminal = true
        }
        val clean = release(op)
        if (!clean) synchronized(monitor) { poisoned = true }
        val event =
            when {
                !clean -> Event.HardwareError(error = "ble_cleanup_failed", transport = "BLE")
                denied -> Event.PermissionDenied("BLE")
                unavailable -> Event.HardwareUnavailable("BLE")
                else -> Event.HardwareError(error = code, transport = "BLE")
            }
        publish { synchronized(monitor) { if (!closed && current === op) event else null } }
    }

    private fun unavailable() =
        publish {
            synchronized(monitor) { if (!closed && current == null) Event.HardwareUnavailable("BLE") else null }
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
        val lease =
            synchronized(monitor) {
                op.terminal = true
                op.writes.clear()
                op.retiredCompletions.clear()
                op.peers.clear()
                op.inFlight = null
                op.pendingBytes = 0
                op.lease.getAndSet(null)
            }
        return closeLease(lease)
    }

    private fun stop() {
        val previous = synchronized(monitor) { current.also { current = null } }
        if (!release(previous)) {
            synchronized(monitor) { poisoned = true }
            publish { synchronized(monitor) { if (!closed && current == null) Event.HardwareError("ble_cleanup_failed", "BLE") else null } }
        }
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

    private fun callbacks(op: Operation): BlePeripheralCallbacks {
        val owner = WeakReference(this)
        return object : BlePeripheralCallbacks {
            private fun dispatch(action: (BlePeripheralRuntime) -> Unit) {
                val runtime = owner.get()
                if (runtime == null) closeLease(op.lease.getAndSet(null)) else action(runtime)
            }

            override fun serviceAdded(success: Boolean) = dispatch { it.serviceAdded(op, success) }

            override fun connected(deviceId: String) = dispatch { it.connected(op, deviceId) }

            override fun disconnected(
                deviceId: String,
                status: Int,
            ) = dispatch { it.disconnected(op, deviceId, status) }

            override fun received(
                deviceId: String,
                uuid: UUID,
                value: ByteArray,
            ) = dispatch { it.received(op, deviceId, uuid, value) }

            override fun descriptorWritten(
                deviceId: String,
                characteristic: UUID,
                descriptor: UUID,
                value: ByteArray,
            ) = dispatch {
                it.descriptorWritten(op, deviceId, characteristic, descriptor, value)
            }

            override fun mtuChanged(
                deviceId: String,
                mtu: Int,
            ) = dispatch { it.mtuChanged(op, deviceId, mtu) }

            override fun notificationSent(
                deviceId: String,
                success: Boolean,
            ) = dispatch { it.notificationSent(op, deviceId, success) }

            override fun failure(reason: BlePeripheralFailure) =
                dispatch {
                    when (reason) {
                        BlePeripheralFailure.Denied -> it.fail(op, denied = true)
                        BlePeripheralFailure.Unavailable -> it.fail(op, unavailable = true)
                        BlePeripheralFailure.Io -> it.fail(op)
                        BlePeripheralFailure.Capacity -> it.fail(op, code = "ble_callback_queue_full")
                    }
                }
        }
    }

    private companion object {
        fun closeLease(lease: BlePeripheralSession?): Boolean =
            try {
                lease?.close()
                true
            } catch (_: Exception) {
                false
            }

        fun validId(id: String): Boolean = id.length in 1..128 && id.none(Char::isISOControl) && id.toByteArray(Charsets.UTF_8).size <= 128
    }
}
