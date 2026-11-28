// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import app.vauchi.contract.BleLinkDirection
import app.vauchi.contract.Command
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

// Feature: contact_exchange.feature @exchange — prepared peripheral lifetime and I/O.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class BlePeripheralRuntimeTest {
    private data class Notification(
        val peer: String,
        val uuid: UUID,
        val data: ByteArray,
        val confirm: Boolean,
    )

    private class Session(
        val profile: NativeBlePeripheralProfile,
        val callbacks: BlePeripheralCallbacks,
    ) : BlePeripheralSession {
        var starts = 0
        var advertisements = 0
        var closes = 0
        var startAccepted = true
        var notificationAccepted = true
        var closeFails = false
        var startFailure: Exception? = null
        var onNotification: ((String) -> Unit)? = null
        val notifications = mutableListOf<Notification>()
        val disconnects = mutableListOf<String>()

        override fun start(): Boolean {
            starts++
            startFailure?.let { throw it }
            return startAccepted
        }

        override fun advertise() {
            advertisements++
        }

        override fun notifyCharacteristic(
            deviceId: String,
            uuid: UUID,
            value: ByteArray,
            confirm: Boolean,
        ): Boolean {
            notifications.add(Notification(deviceId, uuid, value, confirm))
            onNotification?.invoke(deviceId)
            return notificationAccepted
        }

        override fun disconnect(deviceId: String) {
            disconnects.add(deviceId)
        }

        override fun close() {
            closes++
            if (closeFails) error("private native cleanup state")
        }
    }

    private class Host(
        limits: BlePeripheralLimits,
    ) {
        val sessions = mutableListOf<Session>()
        val events = mutableListOf<Event>()
        var admit = true
        var beforeAdmission: (() -> Unit)? = null
        var onOpen: (Session) -> Unit = {}
        val runtime =
            BlePeripheralRuntime(
                platform =
                    BlePeripheralPlatform { profile, callbacks ->
                        Session(profile, callbacks).also {
                            sessions.add(it)
                            onOpen(it)
                        }
                    },
                sink =
                    BlePeripheralEventSink { event ->
                        beforeAdmission?.also { beforeAdmission = null }?.invoke()
                        if (!admit) {
                            DeliveryError.Full
                        } else {
                            val next = event()
                            if (next == null) {
                                DeliveryError.Inactive
                            } else {
                                events.add(next)
                                null
                            }
                        }
                    },
                limits = limits,
            )

        fun start(command: Command.BleStartAdvertising = PreparedBleFixtures.peripheral()): Session {
            assertTrue(runtime.execute(command))
            return sessions.last()
        }

        fun connected(peer: String = "peer"): Session {
            val session = start()
            session.callbacks.serviceAdded(true)
            session.callbacks.connected(peer)
            return session
        }

        fun write(
            vararg data: Int,
            peer: String = "peer",
        ) = runtime.execute(
            Command.BleWriteCharacteristic(
                deviceId = peer,
                direction = BleLinkDirection.Inbound,
                uuid = "10111213-1415-1617-1819-1a1b1c1d1e1f",
                data = data.map(Int::toUByte),
            ),
        )
    }

    private val hosts = mutableListOf<Host>()

    private fun host(limits: BlePeripheralLimits = BlePeripheralLimits()): Host = Host(limits).also(hosts::add)

    @After fun closePorts() {
        hosts.forEach { it.runtime.close() }
    }

    @Test
    fun registersThePreparedServiceBeforeAdvertisingAndPublishesInboundObservations() {
        val host = host()
        val session = host.start()
        assertEquals(1, session.starts)
        assertEquals(0, session.advertisements)
        session.callbacks.serviceAdded(true)
        assertEquals(1, session.advertisements)
        session.callbacks.connected("peer")
        val characteristic =
            session.profile.service.characteristics
                .single()
                .uuid
        val descriptor =
            session.profile.service.characteristics
                .single()
                .descriptors
                .single()
                .uuid
        session.callbacks.descriptorWritten("peer", characteristic, descriptor, byteArrayOf(1, 0))
        val data = byteArrayOf(7, 8)
        session.callbacks.received("peer", characteristic, data)
        data.fill(99)
        session.callbacks.mtuChanged("peer", 247)
        assertEquals(
            listOf(
                Event.BleConnected(deviceId = "peer", direction = BleLinkDirection.Inbound),
                Event.BleGattReady(deviceId = "peer"),
                Event.BleCharacteristicNotified(
                    deviceId = "peer",
                    direction = BleLinkDirection.Inbound,
                    uuid = characteristic.toString(),
                    data = listOf(7u, 8u),
                ),
                Event.BleMtuNegotiated(deviceId = "peer", mtu = 247u),
            ),
            host.events,
        )
    }

    @Test
    fun missingPreparationFailsWithoutAcquiringOrReconstructingNativeWork() {
        val host = host()
        assertTrue(host.runtime.execute(PreparedBleFixtures.peripheral().copy(prepared = null)))
        assertEquals(emptyList<Session>(), host.sessions)
        assertEquals(listOf(Event.HardwareError(error = "ble_invalid_preparation", transport = "BLE")), host.events)
    }

    @Test
    fun replacementAndStopReleaseExactlyOnceAndFenceAllOldCallbacks() {
        val host = host()
        val old = host.start()
        val current = host.start()
        old.callbacks.serviceAdded(true)
        old.callbacks.connected("old-peer")
        old.callbacks.failure(BlePeripheralFailure.Denied)
        current.callbacks.serviceAdded(true)
        assertEquals(1, old.closes)
        assertEquals(0, old.advertisements)
        assertEquals(1, current.advertisements)
        assertTrue(host.runtime.execute(Command.BleStopAdvertising))
        assertTrue(host.runtime.execute(Command.BleStopAdvertising))
        current.callbacks.connected("late-peer")
        assertEquals(1, current.closes)
        assertEquals(emptyList<Event>(), host.events)
    }

    @Test
    fun anAcquisitionReturningAfterCloseIsReleasedWithoutStarting() {
        val host = host()
        host.onOpen = { host.runtime.close() }
        val late = host.start()
        assertEquals(0, late.starts)
        assertEquals(1, late.closes)
        assertFalse(host.runtime.execute(Command.BleStopAdvertising))
        late.callbacks.connected("late-peer")
        assertEquals(emptyList<Event>(), host.events)
    }

    @Test
    fun partialStartFailureReleasesTheLeaseWithoutPublishingNativeExceptionText() {
        val host = host()
        host.onOpen = { it.startFailure = SecurityException("private native state") }
        val session = host.start()
        assertEquals(1, session.closes)
        assertEquals(listOf(Event.PermissionDenied("BLE")), host.events)
    }

    @Test
    fun notificationsAreOwnedSerializedAndAccountedUntilNativeCompletion() {
        val host = host()
        val session = host.connected()
        val data = mutableListOf<UByte>(1u, 2u)
        assertTrue(
            host.runtime.execute(
                Command.BleWriteCharacteristic(
                    deviceId = "peer",
                    direction = BleLinkDirection.Inbound,
                    uuid =
                        session.profile.service.characteristics
                            .single()
                            .uuid
                            .toString(),
                    data = data,
                ),
            ),
        )
        data[0] = 99u
        assertTrue(host.write(3, 4))
        assertEquals(1, session.notifications.size)
        session.callbacks.notificationSent("different-peer", true)
        assertEquals(1, session.notifications.size)
        session.callbacks.notificationSent("peer", true)
        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), session.notifications.map { frame -> frame.data.map { it.toInt() } })
        assertEquals(listOf(false, false), session.notifications.map(Notification::confirm))
    }

    @Test
    fun queueExhaustionIsTerminalInsteadOfDroppingWrites() {
        val host = host(BlePeripheralLimits(pendingWrites = 2, pendingBytes = 4))
        val session = host.connected()
        host.write(1, 2)
        host.write(3, 4)
        host.write(5)
        assertEquals(1, session.notifications.size)
        assertEquals(1, session.closes)
        assertEquals(Event.HardwareError(error = "ble_write_queue_full", transport = "BLE"), host.events.last())
        session.callbacks.notificationSent("peer", true)
        assertEquals(1, session.notifications.size)
    }

    @Test
    fun cancellationIsCheckedInsideHostAdmissionAndRefusalStopsNativeWork() {
        val host = host()
        val session = host.connected()
        host.beforeAdmission = { host.runtime.execute(Command.BleStopAdvertising) }
        session.callbacks.received(
            "peer",
            session.profile.service.characteristics
                .single()
                .uuid,
            byteArrayOf(7),
        )
        assertEquals(listOf(Event.BleConnected(deviceId = "peer", direction = BleLinkDirection.Inbound)), host.events)
        assertEquals(1, session.closes)
        val next = host.connected()
        host.admit = false
        next.callbacks.received(
            "peer",
            next.profile.service.characteristics
                .single()
                .uuid,
            byteArrayOf(8),
        )
        assertEquals(1, next.closes)
        assertFalse(host.runtime.execute(Command.BleStopAdvertising))
    }

    @Test
    fun disconnectingAnInflightPeerDoesNotStallOtherPeersOrAcknowledgeTheirWrites() {
        val host = host()
        val session = host.connected("a")
        session.callbacks.connected("b")
        host.write(1, peer = "a")
        host.write(2, peer = "b")
        session.callbacks.disconnected("a", 0)
        assertEquals(listOf("a", "b"), session.notifications.map(Notification::peer))
        host.write(3, peer = "b")
        session.callbacks.notificationSent("a", false)
        assertEquals(2, session.notifications.size)
        session.callbacks.notificationSent("b", true)
        assertEquals(listOf(listOf(1), listOf(2), listOf(3)), session.notifications.map { frame -> frame.data.map { it.toInt() } })
    }

    @Test
    fun reconnectCannotReuseAnUnresolvedCompletionForTheSameNativeAddress() {
        val host = host()
        val session = host.connected("a")
        host.write(1, peer = "a")
        session.callbacks.disconnected("a", 0)
        session.callbacks.connected("a")
        host.write(2, peer = "a")
        assertEquals(1, session.notifications.size)
        assertEquals(1, session.closes)
        assertEquals(Event.HardwareError(error = "ble_notification_completion_uncertain", transport = "BLE"), host.events.last())
    }

    @Test
    fun aLateCompletionReleasesQuarantineWithoutInventingAnAcknowledgement() {
        val host = host()
        val session = host.connected("a")
        host.write(1, peer = "a")
        session.callbacks.disconnected("a", 0)
        session.callbacks.notificationSent("a", false)
        session.callbacks.connected("a")
        host.write(2, peer = "a")
        assertEquals(listOf(listOf(1), listOf(2)), session.notifications.map { frame -> frame.data.map { it.toInt() } })
        assertEquals(0, session.closes)
        assertEquals(emptyList<Event.HardwareError>(), host.events.filterIsInstance<Event.HardwareError>())
    }

    @Test
    fun unresolvedRetirementsHaveABoundedNativeResourceBudget() {
        val host = host(BlePeripheralLimits(peers = 2))
        val session = host.connected("a")
        for (peer in listOf("a", "b", "c")) {
            if (peer != "a") session.callbacks.connected(peer)
            host.write(1, peer = peer)
            session.callbacks.disconnected(peer, 0)
        }
        assertEquals(Event.HardwareError(error = "ble_notification_retirement_full", transport = "BLE"), host.events.last())
        assertEquals(1, session.closes)
    }

    @Test
    fun descriptorBytesAreOwnedBeforeAdmissionAndObservationsCannotCrossReconnections() {
        val host = host()
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val condition = prepared.readinessConditions.single()
        val session =
            host.start(
                command.copy(prepared = prepared.copy(readinessConditions = listOf(condition, condition.copy(valuePrefix = listOf(2u))))),
            )
        session.callbacks.connected("peer")
        val characteristic =
            session.profile.service.characteristics
                .single()
                .uuid
        val descriptor =
            session.profile.service.characteristics
                .single()
                .descriptors
                .single()
                .uuid
        host.beforeAdmission = {
            session.callbacks.disconnected("peer", 0)
            session.callbacks.connected("peer")
        }
        session.callbacks.descriptorWritten("peer", characteristic, descriptor, byteArrayOf(1))
        session.callbacks.descriptorWritten("peer", characteristic, descriptor, byteArrayOf(2))
        assertEquals(emptyList<Event.BleGattReady>(), host.events.filterIsInstance<Event.BleGattReady>())
        val value = byteArrayOf(1)
        host.beforeAdmission = { value[0] = 0 }
        session.callbacks.descriptorWritten("peer", characteristic, descriptor, value)
        assertEquals(listOf(Event.BleGattReady("peer")), host.events.filterIsInstance<Event.BleGattReady>())
    }

    @Test
    fun oldDisconnectAndMtuObservationsCannotRetireOrModifyAReplacementPeer() {
        val host = host()
        val session = host.connected("peer")
        host.beforeAdmission = {
            session.callbacks.disconnected("peer", 0)
            session.callbacks.connected("peer")
        }
        session.callbacks.disconnected("peer", 0)
        assertEquals(1, host.events.filterIsInstance<Event.BleDisconnected>().size)
        host.beforeAdmission = {
            session.callbacks.disconnected("peer", 0)
            session.callbacks.connected("peer")
        }
        session.callbacks.mtuChanged("peer", 247)
        assertEquals(emptyList<Event.BleMtuNegotiated>(), host.events.filterIsInstance<Event.BleMtuNegotiated>())
        session.callbacks.mtuChanged("peer", 256)
        assertEquals(listOf(Event.BleMtuNegotiated("peer", 256u)), host.events.filterIsInstance<Event.BleMtuNegotiated>())
    }

    @Test
    fun descriptorCallbackBytesAreSnapshottedBeforeWaitingForHostAdmission() {
        val host = host()
        val session = host.connected("peer")
        val characteristic =
            session.profile.service.characteristics
                .single()
                .uuid
        val descriptor =
            session.profile.service.characteristics
                .single()
                .descriptors
                .single()
                .uuid
        val value = byteArrayOf(1)
        host.beforeAdmission = { value[0] = 0 }
        session.callbacks.descriptorWritten("peer", characteristic, descriptor, value)
        assertEquals(listOf(Event.BleGattReady("peer")), host.events.filterIsInstance<Event.BleGattReady>())
    }

    @Test
    fun anOldMtuSnapshotIsNotAppliedToTheSameAddressAfterReconnection() {
        val host = host()
        val session = host.connected("peer")
        host.beforeAdmission = {
            session.callbacks.disconnected("peer", 0)
            session.callbacks.connected("peer")
        }
        session.callbacks.mtuChanged("peer", 247)
        assertEquals(emptyList<Event.BleMtuNegotiated>(), host.events.filterIsInstance<Event.BleMtuNegotiated>())
    }

    @Test
    fun quarantinedCompletionsStillConsumeBothWriteAndByteBudgets() {
        for (limits in listOf(
            BlePeripheralLimits(pendingWrites = 2, pendingBytes = 10),
            BlePeripheralLimits(pendingWrites = 3, pendingBytes = 4),
        )) {
            val host = host(limits)
            val session = host.connected("a")
            session.callbacks.connected("b")
            host.write(1, 2, peer = "a")
            host.write(3, 4, peer = "b")
            session.callbacks.disconnected("a", 0)
            assertEquals(2, session.notifications.size)
            host.write(5, peer = "b")
            assertEquals(Event.HardwareError(error = "ble_write_queue_full", transport = "BLE"), host.events.last())
            assertEquals(1, session.closes)
        }
    }

    @Test
    fun cleanupFailurePoisonsReacquisitionInsteadOfAccumulatingNativeLeases() {
        val host = host()
        val session = host.connected()
        session.closeFails = true
        host.start()
        host.start()
        assertEquals(1, host.sessions.size)
        assertEquals(1, session.closes)
        assertEquals(Event.HardwareError(error = "ble_cleanup_failed", transport = "BLE"), host.events.last())
        assertEquals(0, host.events.filterIsInstance<Event.PermissionDenied>().size)
    }

    @Test
    fun registrationAndNativeNotificationRefusalAreExplicitTerminalFailures() {
        val refused = host()
        refused.onOpen = { it.startAccepted = false }
        val refusedSession = refused.start()
        assertEquals(listOf(Event.HardwareError(error = "ble_service_registration_failed", transport = "BLE")), refused.events)
        assertEquals(1, refusedSession.closes)
        assertEquals(0, refusedSession.advertisements)
        val notify = host()
        val session = notify.connected()
        session.notificationAccepted = false
        notify.write(7)
        assertEquals(Event.HardwareError(error = "ble_notification_failed", transport = "BLE"), notify.events.last())
        assertEquals(1, session.closes)
    }

    @Test
    fun readinessHistoryIsPerPeerAndAnEmptyPrerequisiteIsImmediatelyReady() {
        val host = host()
        val command = PreparedBleFixtures.peripheral()
        val prepared = command.prepared!!
        val condition = prepared.readinessConditions.single()
        val session =
            host.start(
                command.copy(prepared = prepared.copy(readinessConditions = listOf(condition, condition.copy(valuePrefix = listOf(2u))))),
            )
        session.callbacks.connected("a")
        session.callbacks.connected("b")
        val characteristic =
            session.profile.service.characteristics
                .single()
                .uuid
        val descriptor =
            session.profile.service.characteristics
                .single()
                .descriptors
                .single()
                .uuid
        session.callbacks.descriptorWritten("a", characteristic, descriptor, byteArrayOf(1))
        session.callbacks.descriptorWritten("b", characteristic, descriptor, byteArrayOf(2))
        assertEquals(emptyList<Event.BleGattReady>(), host.events.filterIsInstance<Event.BleGattReady>())
        session.callbacks.descriptorWritten("a", characteristic, descriptor, byteArrayOf(2))
        session.callbacks.descriptorWritten("b", characteristic, descriptor, byteArrayOf(1))
        assertEquals(listOf(Event.BleGattReady("a"), Event.BleGattReady("b")), host.events.filterIsInstance<Event.BleGattReady>())
        val immediate = host()
        val ready = immediate.start(command.copy(prepared = prepared.copy(readinessConditions = emptyList())))
        ready.callbacks.connected("peer")
        assertEquals(listOf(Event.BleConnected("peer", BleLinkDirection.Inbound), Event.BleGattReady("peer")), immediate.events)
    }

    @Test
    fun completionCallbacksMayRunSynchronouslyWithoutRecursiveQueueDraining() {
        val host = host()
        val session = host.connected()
        for (index in 0 until 512) host.write(index)
        assertEquals(1, session.notifications.size)
        session.onNotification = { session.callbacks.notificationSent(it, true) }
        session.callbacks.notificationSent("peer", true)
        assertEquals((0 until 512).map { it and 255 }, session.notifications.map { it.data.single().toInt() and 255 })
        assertEquals(0, session.closes)
        assertEquals(emptyList<Event.HardwareError>(), host.events.filterIsInstance<Event.HardwareError>())
    }

    @Test
    fun outgoingDirectionIsLeftForTheCentralAndIncomingFramesAreBounded() {
        val host = host()
        val session = host.connected()
        assertFalse(
            host.runtime.execute(
                Command.BleWriteCharacteristic(
                    deviceId = "peer",
                    direction = BleLinkDirection.Outbound,
                    uuid =
                        session.profile.service.characteristics
                            .single()
                            .uuid
                            .toString(),
                    data = listOf(7u),
                ),
            ),
        )
        assertFalse(host.runtime.execute(Command.BleDisconnect(deviceId = "peer", direction = BleLinkDirection.Outbound)))
        assertEquals(emptyList<Notification>(), session.notifications)
        assertEquals(emptyList<String>(), session.disconnects)
        session.callbacks.received(
            "peer",
            session.profile.service.characteristics
                .single()
                .uuid,
            ByteArray(513),
        )
        assertEquals(Event.HardwareError(error = "ble_invalid_frame", transport = "BLE"), host.events.last())
        assertEquals(emptyList<Event.BleCharacteristicNotified>(), host.events.filterIsInstance<Event.BleCharacteristicNotified>())
        assertEquals(1, session.closes)
    }

    @Test
    fun exceedingTheNativePeerBudgetReleasesTheSessionWithoutInventingAnotherConnection() {
        val host = host(BlePeripheralLimits(peers = 1))
        val session = host.connected("a")
        session.callbacks.connected("b")
        assertEquals(listOf(Event.BleConnected("a", BleLinkDirection.Inbound)), host.events.filterIsInstance<Event.BleConnected>())
        assertEquals(Event.HardwareError(error = "ble_peer_capacity_exhausted", transport = "BLE"), host.events.last())
        assertEquals(1, session.closes)
    }
}
