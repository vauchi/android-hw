// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Feature: sync_updates.feature; OS cost facts only, Core owns update policy. */
class AndroidNetworkCostPortTest {
    private val device = NetworkCostDevice()
    private val events = mutableListOf<Event>()
    private val port = AndroidNetworkCostPort(device, events::add)

    private fun cost(value: NetworkCost) = Event.NetworkCostChanged(value)

    @Test
    fun startupPublishesTheCurrentCostAndRetainsOneNativeSubscription() {
        assertEquals(true, port.start())
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
        assertEquals(1, device.subscriptions)
        assertEquals(true, port.start())
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
        assertEquals(1, device.subscriptions)
        port.close()
        assertEquals(0, device.subscriptions)
    }

    @Test
    fun oneOffReadsNeitherSubscribeNorPublishEvents() {
        for (value in NetworkCost.entries) {
            device.cost = value
            assertEquals(value, port.currentCost())
        }
        assertEquals(0, device.subscriptions)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun failedOneOffReadsReturnUnknown() {
        device.readFailure = SecurityException("private/path secret")
        assertEquals(NetworkCost.Unknown, port.currentCost())
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun nativeChangesBecomeTypedEventsWithConsecutiveDuplicatesCoalesced() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.enum<NetworkCost>(), 1..100)) { changes ->
                val native = NetworkCostDevice()
                val observed = mutableListOf<Event>()
                val monitor = AndroidNetworkCostPort(native, observed::add)
                assertEquals(true, monitor.start())
                changes.forEach(native::emit)
                val expected =
                    (listOf(NetworkCost.Metered) + changes)
                        .fold(mutableListOf<NetworkCost>()) { result, value ->
                            if (result.lastOrNull() != value) result.add(value)
                            result
                        }.map(::cost)
                assertEquals(expected, observed)
                monitor.close()
                assertEquals(0, native.subscriptions)
            }
        }

    @Test
    fun anObservationDuringRegistrationCannotBeOverwrittenByAnOlderSnapshot() {
        device.cost = NetworkCost.Metered
        device.immediate = NetworkCost.Unmetered
        assertEquals(true, port.start())
        assertEquals(listOf(cost(NetworkCost.Unmetered)), events)
    }

    @Test
    fun stopReleasesNativeOwnershipAndIgnoresLateCallbacks() {
        port.start()
        val stale = device.callbacks.single()
        port.stop()
        port.stop()
        stale(NetworkCost.Unmetered)
        assertEquals(0, device.subscriptions)
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
    }

    @Test
    fun restartPublishesAFreshSnapshotAndFencesThePriorSubscription() {
        port.start()
        val stale = device.callbacks.single()
        port.stop()
        device.cost = NetworkCost.Unmetered
        assertEquals(true, port.start())
        stale(NetworkCost.Unknown)
        assertEquals(listOf(cost(NetworkCost.Metered), cost(NetworkCost.Unmetered)), events)
        device.emit(NetworkCost.Metered)
        assertEquals(listOf(cost(NetworkCost.Metered), cost(NetworkCost.Unmetered), cost(NetworkCost.Metered)), events)
        port.close()
        assertEquals(0, device.subscriptions)
    }

    @Test
    fun closeIsTerminalEvenWhenAnOldCallbackArrivesLater() {
        port.start()
        val stale = device.callbacks.single()
        port.close()
        port.close()
        stale(NetworkCost.Unmetered)
        assertEquals(false, port.start())
        assertEquals(NetworkCost.Unknown, port.currentCost())
        assertEquals(0, device.subscriptions)
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
    }

    @Test
    fun registrationFailureReportsUnknownAndSanitizedErrorWithoutRetainingCallbacks() {
        device.observeFailure = SecurityException("private/path secret")
        assertEquals(false, port.start())
        device.callbacks.single()(NetworkCost.Unmetered)
        assertEquals(listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), cost(NetworkCost.Unknown)), events)
        assertEquals(0, device.subscriptions)
        device.observeFailure = null
        assertEquals(true, port.start())
        assertEquals(cost(NetworkCost.Metered), events.last())
        port.close()
    }

    @Test
    fun aFailedStartupSnapshotKeepsTheWatchAndCanRecoverOnAnObservation() {
        device.readFailure = SecurityException("private/path secret")
        assertEquals(true, port.start())
        assertEquals(listOf(Event.HardwareError("network_cost_read_failed", "network_cost"), cost(NetworkCost.Unknown)), events)
        device.emit(NetworkCost.Unmetered)
        assertEquals(cost(NetworkCost.Unmetered), events.last())
        assertEquals(1, device.subscriptions)
        port.close()
        assertEquals(0, device.subscriptions)
    }

    @Test
    fun aFailedStopFencesEventsAndRejectsFurtherAcquisition() {
        port.start()
        device.closeFailure = SecurityException("private/path secret")
        port.stop()
        device.emit(NetworkCost.Unmetered)
        assertEquals(false, port.start())
        assertEquals(listOf(cost(NetworkCost.Metered), Event.HardwareError("network_cost_stop_failed", "network_cost")), events)
    }

    @Test
    fun closeRemainsTerminalIfNativeCleanupFails() {
        port.start()
        device.closeFailure = SecurityException("private/path secret")
        port.close()
        device.emit(NetworkCost.Unmetered)
        assertEquals(false, port.start())
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
    }

    @Test
    fun stoppingFromAnImmediateObservationReleasesTheReturningNativeLease() {
        device.immediate = NetworkCost.Unmetered
        lateinit var monitor: AndroidNetworkCostPort
        monitor =
            AndroidNetworkCostPort(device) { event ->
                events.add(event)
                monitor.stop()
            }
        assertEquals(false, monitor.start())
        assertEquals(0, device.subscriptions)
        assertEquals(listOf(cost(NetworkCost.Unmetered)), events)
        monitor.close()
    }

    @Test
    fun aFailedRegistrationCannotLeaveItsLastObservationAsCurrentKnowledge() {
        device.immediate = NetworkCost.Unmetered
        device.observeFailure = SecurityException("private/path secret")
        assertEquals(false, port.start())
        assertEquals(
            listOf(
                cost(NetworkCost.Unmetered),
                Event.HardwareError("network_cost_start_failed", "network_cost"),
                cost(NetworkCost.Unknown),
            ),
            events,
        )
    }

    @Test
    fun closingFromARegistrationErrorPreventsFurtherEventDelivery() {
        device.observeFailure = SecurityException("private/path secret")
        lateinit var monitor: AndroidNetworkCostPort
        monitor =
            AndroidNetworkCostPort(device) { event ->
                events.add(event)
                monitor.close()
            }
        assertEquals(false, monitor.start())
        assertEquals(listOf(Event.HardwareError("network_cost_start_failed", "network_cost")), events)
    }

    @Test
    fun aReentrantRestartFromAnErrorCannotBeOverwrittenByTheFailedAttempt() {
        device.cost = NetworkCost.Unmetered
        device.observeFailure = SecurityException("private/path secret")
        lateinit var monitor: AndroidNetworkCostPort
        monitor =
            AndroidNetworkCostPort(device) { event ->
                events.add(event)
                if (event is Event.HardwareError) {
                    device.observeFailure = null
                    assertEquals(true, monitor.start())
                }
            }
        assertEquals(false, monitor.start())
        assertEquals(listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), cost(NetworkCost.Unmetered)), events)
        assertEquals(1, device.subscriptions)
        monitor.close()
        assertEquals(0, device.subscriptions)
    }
}
