// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.os.Looper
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.UUID

// Feature: contact_exchange.feature @exchange — execute Core's prepared central setup.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class BleCentralRuntimeTest {
    private class Session(
        val callbacks: BleCentralCallbacks,
    ) : BleCentralSession {
        val calls = mutableListOf<BleGattOperation>()
        var starts = 0
        var closes = 0
        var requestedMtu = 0
        var mtuAccepted = true
        var complete = true
        var closeFails = false
        var admission = BleGattAdmission.Accepted
        var performError: Exception? = null

        override fun start(): Boolean {
            starts++
            return true
        }

        override fun requestMtu(mtu: Int): Boolean {
            requestedMtu = mtu
            return mtuAccepted
        }

        override fun isComplete(): Boolean = complete

        override fun perform(operation: BleGattOperation): BleGattAdmission {
            performError?.let { throw it }
            calls.add(operation)
            return admission
        }

        override fun close() {
            closes++
            if (closeFails) error("private native state")
        }
    }

    private val command = PreparedBleFixtures.central()
    private val profile = NativeBleCentralProfile.from(command)
    private val characteristic = profile.requiredCharacteristics.single()
    private val subscription = profile.subscriptions.single()
    private val events = mutableListOf<Event>()
    private val sessions = mutableListOf<Session>()
    private var onOpen: (() -> Unit)? = null
    private var openError: Exception? = null
    private var unavailable = false
    private var admissionError: DeliveryError? = null
    private var budget = BleCentralLimits()
    private val runtime by lazy {
        BleCentralRuntime(
            { _, _, callbacks ->
                openError?.let { throw it }
                if (unavailable) {
                    null
                } else {
                    Session(callbacks).also {
                        sessions.add(it)
                        onOpen?.also { onOpen = null }?.invoke()
                    }
                }
            },
            { factory ->
                factory()?.let(events::add)
                admissionError
            },
            AndroidBleGattScheduler(),
            budget,
        )
    }
    private val session get() = sessions.last()

    @After fun close() {
        runtime.close()
    }

    private fun start() {
        assertTrue(runtime.execute(command))
    }

    private fun connect() {
        session.callbacks.connectionChanged(true, 0)
    }

    private fun discover() {
        connect()
        session.callbacks.mtuChanged(247, true)
        session.callbacks.servicesDiscovered(true)
    }

    private fun ready() {
        discover()
        session.callbacks.descriptorWritten(characteristic, subscription.descriptor, true)
    }

    private fun write(
        peer: String = command.deviceId,
        direction: BleLinkDirection = BleLinkDirection.Outbound,
    ) = Command.BleWriteCharacteristic(listOf(4u, 5u), peer, direction, characteristic.toString())

    private fun advance(millis: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))

    @Test fun setupPrecedesQueuedApplicationWorkAndReadinessFollowsSubscriptionCompletion() {
        start()
        assertEquals(1, session.starts)
        assertTrue(runtime.execute(write()))
        assertEquals(emptyList<BleGattOperation>(), session.calls)
        connect()
        assertEquals(247, session.requestedMtu)
        assertEquals(0, session.calls.size)
        session.callbacks.mtuChanged(240, true)
        assertEquals(listOf(BleGattOperation.Discover), session.calls)
        session.callbacks.servicesDiscovered(true)
        assertTrue(session.calls.last() is BleGattOperation.Subscribe)
        assertEquals(0, events.filterIsInstance<Event.BleConnected>().size)
        session.callbacks.descriptorWritten(characteristic, subscription.descriptor, true)
        assertEquals(
            listOf(Event.BleGattReady(command.deviceId), Event.BleConnected(command.deviceId, BleLinkDirection.Outbound)),
            events.filter { it is Event.BleGattReady || it is Event.BleConnected },
        )
        assertTrue(session.calls.last() is BleGattOperation.Write)
        assertEquals(profile.writeModes[characteristic], (session.calls.last() as BleGattOperation.Write).mode)
        session.callbacks.written(characteristic, true)
        assertEquals(0, session.closes)
    }

    @Test fun incompleteServicesConsumeOnlyPreparedDiscoveryDelays() {
        start()
        session.complete = false
        discover()
        assertEquals(1, session.calls.size)
        advance(49)
        assertEquals(1, session.calls.size)
        advance(1)
        assertEquals(2, session.calls.size)
        session.callbacks.servicesDiscovered(true)
        advance(100)
        assertEquals(3, session.calls.size)
        session.complete = true
        session.callbacks.servicesDiscovered(true)
        session.callbacks.descriptorWritten(characteristic, subscription.descriptor, true)
        assertEquals(1, events.filterIsInstance<Event.BleConnected>().size)
    }

    @Test fun refusedMtuRequestAndFailedMtuCallbackBothContinueWithoutInventingAMtu() {
        start()
        session.mtuAccepted = false
        connect()
        assertEquals(listOf(BleGattOperation.Discover), session.calls)
        start()
        connect()
        session.callbacks.mtuChanged(23, false)
        assertEquals(listOf(BleGattOperation.Discover), session.calls)
        assertEquals(0, events.filterIsInstance<Event.BleMtuNegotiated>().size)
    }

    @Test fun readAndNotificationOwnRawBytesAndPreserveOutboundDirection() {
        start()
        ready()
        assertTrue(runtime.execute(Command.BleReadCharacteristic(command.deviceId, BleLinkDirection.Outbound, characteristic.toString())))
        val data = byteArrayOf(9, 10)
        session.callbacks.read(characteristic, true, data)
        session.callbacks.notified(characteristic, data)
        data.fill(99)
        assertEquals(listOf(9.toUByte(), 10.toUByte()), events.filterIsInstance<Event.BleCharacteristicRead>().single().data)
        val notification = events.filterIsInstance<Event.BleCharacteristicNotified>().single()
        assertEquals(listOf(9.toUByte(), 10.toUByte()), notification.data)
        assertEquals(BleLinkDirection.Outbound, notification.direction)
    }

    @Test fun replacementFencesTheOldConnectionAndClosesItsHandleOnce() {
        start()
        val previous = session
        start()
        val current = session
        previous.callbacks.connectionChanged(true, 0)
        previous.callbacks.failure(BleCentralFailure.Io)
        assertEquals(1, previous.closes)
        assertEquals(0, current.requestedMtu)
        assertEquals(0, current.closes)
        ready()
        assertEquals(1, events.filterIsInstance<Event.BleConnected>().size)
    }

    @Test fun commandsForAnotherPeerOrDirectionCannotAlterTheCurrentLink() {
        start()
        ready()
        val before = session.calls.size
        assertTrue(runtime.execute(write(peer = "another-peer")))
        assertFalse(runtime.execute(write(direction = BleLinkDirection.Inbound)))
        assertTrue(runtime.execute(Command.BleDisconnect("another-peer", BleLinkDirection.Outbound)))
        assertEquals(before, session.calls.size)
        assertEquals(0, session.closes)
        assertEquals(0, events.filterIsInstance<Event.HardwareError>().size)
    }

    @Test fun nativeDisconnectClosesAndReportsOnlyOneOutboundObservation() {
        start()
        ready()
        session.callbacks.connectionChanged(false, 19)
        session.callbacks.connectionChanged(false, 19)
        assertEquals(1, session.closes)
        val disconnected = events.filterIsInstance<Event.BleDisconnected>().single()
        assertEquals(BleLinkDirection.Outbound, disconnected.direction)
        assertEquals(command.deviceId, disconnected.deviceId)
    }

    @Test fun invalidCommandOrQueueExhaustionClosesWithAFixedError() {
        budget = BleCentralLimits(pendingOperations = 2)
        start()
        assertTrue(runtime.execute(write()))
        assertEquals(1, session.closes)
        assertEquals(1, events.filterIsInstance<Event.HardwareError>().size)
        start()
        ready()
        runtime.execute(write().copy(uuid = "not-a-uuid"))
        assertEquals("ble_invalid_operation", events.filterIsInstance<Event.HardwareError>().last().error)
    }

    @Test fun permissionAndUnavailableAcquisitionHaveDistinctOutcomes() {
        openError = SecurityException("private platform state")
        start()
        assertEquals(listOf(Event.PermissionDenied("BLE")), events)
        openError = null
        unavailable = true
        start()
        assertEquals(Event.HardwareUnavailable("BLE"), events.last())
    }

    @Test fun nativeFailureAndFailedStatusReleaseQueuedWorkAndFenceLaterCallbacks() {
        start()
        discover()
        session.callbacks.descriptorWritten(characteristic, subscription.descriptor, false)
        session.callbacks.descriptorWritten(characteristic, subscription.descriptor, true)
        assertEquals(1, session.closes)
        assertEquals(0, events.filterIsInstance<Event.BleConnected>().size)
        assertEquals(1, events.filterIsInstance<Event.HardwareError>().size)
        start()
        session.callbacks.failure(BleCentralFailure.Denied)
        assertEquals(Event.PermissionDenied("BLE"), events.last())
        assertEquals(1, session.closes)
    }

    @Test fun refusingHostAdmissionTerminatesNativeWork() {
        start()
        admissionError = DeliveryError.Full
        connect()
        session.callbacks.mtuChanged(247, true)
        assertEquals(1, session.closes)
        assertFalse(runtime.execute(command))
    }

    @Test fun lateAcquisitionIsClosedAndFailedCleanupFencesTheReplacement() {
        onOpen = {
            session.closeFails = true
            runtime.execute(command)
        }
        start()
        assertEquals(2, sessions.size)
        assertEquals(listOf(1, 1), sessions.map { it.closes })
        assertEquals(listOf(0, 1), sessions.map { it.starts })
        start()
        assertEquals(2, sessions.size)
        assertEquals("ble_cleanup_failed", events.filterIsInstance<Event.HardwareError>().last().error)
    }

    @Test fun failedRequestedDisconnectReportsCleanupAndRefusesReacquisition() {
        start()
        ready()
        session.closeFails = true
        runtime.execute(Command.BleDisconnect(command.deviceId, BleLinkDirection.Outbound))
        assertEquals("ble_cleanup_failed", events.filterIsInstance<Event.HardwareError>().single().error)
        start()
        assertEquals(1, sessions.size)
        assertEquals(1, session.closes)
    }

    @Test fun cleanupExceptionFromNativeIoPoisonsTheOwnerBeforeQueueErrorMapping() {
        start()
        ready()
        session.performError = BleCentralCleanupException()
        runtime.execute(write())
        assertEquals("ble_cleanup_failed", events.filterIsInstance<Event.HardwareError>().single().error)
        start()
        assertEquals(1, sessions.size)
        assertEquals(1, session.closes)
    }

    @Test fun laterMtuObservationsAreReportedWithoutRestartingDiscoveryOrSubscriptions() {
        start()
        ready()
        val calls = session.calls.size
        session.callbacks.mtuChanged(100, true)
        assertEquals(100u, events.filterIsInstance<Event.BleMtuNegotiated>().last().mtu)
        assertEquals(calls, session.calls.size)
        start()
        session.mtuAccepted = false
        connect()
        session.callbacks.mtuChanged(128, true)
        assertEquals(128u, events.filterIsInstance<Event.BleMtuNegotiated>().last().mtu)
        assertEquals(listOf(BleGattOperation.Discover), session.calls)
    }
}
