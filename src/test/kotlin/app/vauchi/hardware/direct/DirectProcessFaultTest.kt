// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Looper
import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// Feature: contact_exchange.feature @exchange — native cleanup fault survives hardware-owner replacement.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class DirectProcessFaultTest {
    private class Session(
        val callbacks: DirectCallbacks,
        val signal: DirectCleanupSignal,
    ) : DirectSession {
        var closes = 0

        override fun start() = true

        override fun close() {
            closes++
        }
    }

    private val faulted = DirectProcessFault()
    private val events = mutableListOf<Event>()
    private val sessions = mutableListOf<Session>()
    private val runtimes = mutableListOf<DirectRuntime>()
    private val command = Command.DirectSend(DirectEndpoint(0u, "127.0.0.1", 10u, 17u, "_prepared._tcp."), true, listOf(7u))

    private fun runtime(state: DirectProcessFault = faulted) =
        DirectRuntime(
            { _, callbacks, signal -> Session(callbacks, signal).also(sessions::add) },
            { factory ->
                factory()?.let(events::add)
                null
            },
            state,
        ).also(runtimes::add)

    private fun cleanupEvent() = Event.HardwareError("direct_cleanup_failed", "Direct")

    @After fun close() {
        runtimes.forEach(DirectRuntime::close)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun cleanupFailurePreventsAcquisitionByANewHardwareOwner() {
        val first = runtime()
        assertTrue(first.execute(command))
        sessions.single().signal.failed()
        first.close()
        assertTrue(runtime().execute(command))
        assertEquals(1, sessions.size)
        assertEquals(listOf(cleanupEvent()), events)
    }

    @Test fun anAlreadyRecordedProcessFaultStillNotifiesTheOwningRuntime() {
        assertTrue(runtime().execute(command))
        faulted.failed()
        sessions.single().signal.failed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, sessions.single().closes)
        assertEquals(listOf(cleanupEvent()), events)
    }

    @Test fun aLateOldOwnerFaultFencesTheLiveOwnersNextPublication() {
        val old = runtime()
        assertTrue(old.execute(command))
        val previous = sessions.single()
        old.close()
        val live = runtime()
        assertTrue(live.execute(command))
        previous.signal.failed()
        sessions.last().callbacks.received(byteArrayOf(9))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(cleanupEvent()), events)
        assertTrue(live.execute(command))
        assertEquals(2, sessions.size)
    }

    @Test fun aLateOldOwnerFaultCancelsLiveWorkWithoutWaitingForAnotherNativeCallback() {
        val old = runtime()
        assertTrue(old.execute(command))
        val previous = sessions.single()
        old.close()
        assertTrue(runtime().execute(command))
        val live = sessions.last()
        previous.signal.failed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, live.closes)
        assertEquals(listOf(cleanupEvent()), events)
    }

    @Test fun observerCapacityIsReleasedAfterTerminalCompletion() {
        val state = DirectProcessFault(maximumOwners = 1)
        val first = runtime(state)
        val second = runtime(state)
        assertTrue(first.execute(command))
        assertTrue(second.execute(command))
        assertEquals(1, sessions.size)
        assertEquals(listOf(Event.HardwareError("direct_capacity_exhausted", "Direct")), events)
        assertFalse(state.isFailed)
        sessions.first().callbacks.received(byteArrayOf(9))
        assertTrue(second.execute(command))
        assertEquals(2, sessions.size)
        state.failed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, sessions.last().closes)
        assertEquals(cleanupEvent(), events.last())
    }

    @Test fun replacementWithinOneOwnerReusesItsBoundedObserverReservation() {
        val state = DirectProcessFault(maximumOwners = 1)
        val owner = runtime(state)
        assertTrue(owner.execute(command))
        assertTrue(owner.execute(command))
        assertEquals(2, sessions.size)
        assertEquals(1, sessions.first().closes)
        assertTrue(events.isEmpty())
        state.failed()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, sessions.last().closes)
        assertEquals(listOf(cleanupEvent()), events)
    }

    @Test fun oneDeferredFaultNotifiesEveryLiveOwnerWithoutNativeCallbacks() {
        val state = DirectProcessFault(maximumOwners = 2)
        assertTrue(runtime(state).execute(command))
        assertTrue(runtime(state).execute(command))
        state.failed()
        state.failed()
        assertTrue(events.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(1, 1), sessions.map { it.closes })
        assertEquals(listOf(cleanupEvent(), cleanupEvent()), events)
    }
}
