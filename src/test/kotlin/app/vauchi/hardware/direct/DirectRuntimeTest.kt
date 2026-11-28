// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Looper
import app.vauchi.contract.Command
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.DirectFrame
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — one owned direct command and fenced completion.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class DirectRuntimeTest {
    private class Session(
        val callbacks: DirectCallbacks,
        val cleanup: DirectCleanupSignal,
    ) : DirectSession {
        var starts = 0
        var closes = 0
        var startAccepted = true
        var startError: Exception? = null
        var onStart: (() -> Unit)? = null
        var closeFails = false
        var onClose: (() -> Unit)? = null

        override fun start(): Boolean {
            starts++
            startError?.let { throw it }
            onStart?.invoke()
            return startAccepted
        }

        override fun close() {
            closes++
            onClose?.also { onClose = null }?.invoke()
            if (closeFails) throw DirectSessionCleanupException()
        }
    }

    private val command = Command.DirectSend(DirectEndpoint(12345u, "127.0.0.1", 19u, 29u, "_vauchi-exchange._tcp."), true, listOf(7u))
    private val sessions = mutableListOf<Session>()
    private val requests = mutableListOf<NativeDirectRequest>()
    private val events = mutableListOf<Event>()
    private var openError: Exception? = null
    private var onOpen: ((Session) -> Unit)? = null
    private var beforeAdmission: (() -> Unit)? = null
    private var unavailable = false
    private var refusal: DeliveryError? = null
    private var sinkThrows = false
    private val runtime by lazy {
        DirectRuntime(
            { request, callbacks, cleanup ->
                openError?.let { throw it }
                if (unavailable) {
                    null
                } else {
                    Session(callbacks, cleanup).also {
                        sessions.add(it)
                        requests.add(request)
                        onOpen?.also { onOpen = null }?.invoke(it)
                    }
                }
            },
            { factory ->
                beforeAdmission?.also { beforeAdmission = null }?.invoke()
                if (sinkThrows) error("private host state")
                factory()?.let(events::add)
                refusal
            },
        )
    }
    private val session get() = sessions.last()

    private fun start() = assertTrue(runtime.execute(command))

    private fun cleanupEvent() = Event.HardwareError("direct_cleanup_failed", "Direct")

    @After fun close() {
        runtime.close()
    }

    @Test fun adoptsBeforeStartingAndPublishesOneOwnedPayloadAfterCleanup() {
        start()
        val native = session
        assertEquals(1, native.starts)
        val bytes = byteArrayOf(4, 5)
        native.callbacks.received(bytes)
        bytes[0] = 99
        native.callbacks.received(byteArrayOf(6))
        native.callbacks.failed(DirectFailure.Io)
        assertEquals(listOf(Event.DirectPayloadReceived(listOf(4u, 5u))), events)
        assertEquals(1, native.closes)
        assertEquals(19L, requests.single().ioTimeoutMillis)
        assertEquals(12345L, requests.single().browseTimeoutMillis)
    }

    @Test fun replacementClosesThePreviousLeaseAndRejectsEveryOldCallback() {
        start()
        val old = session
        start()
        assertEquals(1, old.closes)
        old.callbacks.received(byteArrayOf(1))
        old.callbacks.failed(DirectFailure.Denied)
        session.callbacks.received(byteArrayOf(2))
        assertEquals(listOf(Event.DirectPayloadReceived(listOf(2u))), events)
    }

    @Test fun closingDuringNativeOpenClosesTheLateLeaseWithoutStartingIt() {
        onOpen = { runtime.close() }
        start()
        assertEquals(0, session.starts)
        assertEquals(1, session.closes)
        assertTrue(events.isEmpty())
        assertFalse(runtime.execute(command))
    }

    @Test fun replacingDuringNativeOpenCannotStartTheOldLease() {
        onOpen = { start() }
        start()
        assertEquals(2, sessions.size)
        assertEquals(0, sessions.first().starts)
        assertEquals(1, sessions.first().closes)
        assertEquals(1, session.starts)
        sessions.first().callbacks.received(byteArrayOf(1))
        session.callbacks.received(byteArrayOf(2))
        assertEquals(listOf(Event.DirectPayloadReceived(listOf(2u))), events)
    }

    @Test fun aSynchronousNativeCompletionFindsItsLeaseAlreadyOwned() {
        onOpen = { native -> native.onStart = { native.callbacks.received(byteArrayOf(3)) } }
        start()
        assertEquals(1, session.closes)
        assertEquals(listOf(Event.DirectPayloadReceived(listOf(3u))), events)
    }

    @Test fun closeBetweenNativeCallbackAndHostAdmissionFencesThePayload() {
        start()
        beforeAdmission = { runtime.close() }
        session.callbacks.received(byteArrayOf(9))
        assertTrue(events.isEmpty())
        assertEquals(1, session.closes)
    }

    @Test fun replacementBetweenNativeCallbackAndHostAdmissionFencesTheOldPayload() {
        start()
        beforeAdmission = { start() }
        val old = session
        old.callbacks.received(byteArrayOf(1))
        assertTrue(events.isEmpty())
        session.callbacks.received(byteArrayOf(2))
        assertEquals(listOf(Event.DirectPayloadReceived(listOf(2u))), events)
    }

    @Test fun cleanupFailureOverridesSuccessAndPreventsReacquisition() {
        start()
        session.closeFails = true
        session.callbacks.received(byteArrayOf(1))
        assertEquals(listOf(cleanupEvent()), events)
        start()
        assertEquals(1, sessions.size)
        assertEquals(listOf(cleanupEvent(), cleanupEvent()), events)
    }

    @Test fun lateCleanupFailureFromAReplacedOperationFencesTheLiveOperationImmediately() {
        start()
        val old = session
        start()
        val live = session
        old.cleanup.failed()
        live.callbacks.received(byteArrayOf(1))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, live.closes)
        assertEquals(listOf(cleanupEvent()), events)
        start()
        assertEquals(2, sessions.size)
    }

    @Test fun deferredCleanupFailureClosesLiveWorkWithoutEnteringTheHostSynchronously() {
        start()
        val inNative = AtomicBoolean(true)
        beforeAdmission = { assertFalse(inNative.get()) }
        session.cleanup.failed()
        session.cleanup.failed()
        assertTrue(events.isEmpty())
        inNative.set(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, session.closes)
        assertEquals(listOf(cleanupEvent()), events)
    }

    @Test fun cleanupFailureWhileClosingALateLeasePoisonsItsReplacement() {
        onOpen = { native ->
            native.closeFails = true
            start()
        }
        start()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, sessions.size)
        assertEquals(1, session.closes)
        assertEquals(listOf(cleanupEvent()), events)
    }

    private fun assertRefusal(error: DeliveryError) {
        refusal = error
        start()
        session.callbacks.failed(DirectFailure.Io)
        assertFalse(runtime.execute(command))
        assertEquals(1, session.closes)
    }

    @Test fun fullHostAdmissionClosesTheRuntime() = assertRefusal(DeliveryError.Full)

    @Test fun closedHostAdmissionClosesTheRuntime() = assertRefusal(DeliveryError.Closed)

    @Test fun oversizedHostAdmissionClosesTheRuntime() = assertRefusal(DeliveryError.PayloadTooLarge)

    @Test fun invalidHostAdmissionClosesTheRuntime() = assertRefusal(DeliveryError.InvalidEvent)

    @Test fun inactiveAdmissionDoesNotCloseAReplacement() {
        start()
        refusal = DeliveryError.Inactive
        session.callbacks.received(byteArrayOf(1))
        refusal = null
        start()
        session.callbacks.received(byteArrayOf(2))
        assertEquals(2, sessions.size)
        assertEquals(2, events.size)
    }

    @Test fun aThrowingHostClosesRuntimeAdmission() {
        start()
        sinkThrows = true
        session.callbacks.failed(DirectFailure.Io)
        assertFalse(runtime.execute(command))
        assertEquals(1, session.closes)
    }

    @Test fun unavailablePlatformAndRefusedStartAreFixedTerminalFailures() {
        unavailable = true
        start()
        assertEquals(listOf(Event.HardwareUnavailable("Direct")), events)
        unavailable = false
        onOpen = { it.startAccepted = false }
        start()
        assertEquals(Event.HardwareError("direct_io_failed", "Direct"), events.last())
        assertEquals(1, session.closes)
    }

    @Test fun nativePermissionAndUnexpectedExceptionsNeverLeakTheirMessages() {
        openError = SecurityException("private peer data")
        start()
        assertEquals(Event.PermissionDenied("Direct"), events.last())
        openError = IOException("private endpoint")
        start()
        assertEquals(Event.HardwareError("direct_io_failed", "Direct"), events.last())
        openError = null
        onOpen = { it.startError = IOException("private start state") }
        start()
        assertEquals(Event.HardwareError("direct_io_failed", "Direct"), events.last())
        assertEquals(1, session.closes)
    }

    @Test fun nativeFailureReasonsHaveFixedContractEvents() {
        val expected =
            mapOf(
                DirectFailure.Denied to Event.PermissionDenied("Direct"),
                DirectFailure.Unavailable to Event.HardwareUnavailable("Direct"),
                DirectFailure.Io to Event.HardwareError("direct_io_failed", "Direct"),
                DirectFailure.Capacity to Event.HardwareError("direct_capacity_exhausted", "Direct"),
                DirectFailure.Timeout to Event.HardwareError("direct_io_timeout", "Direct"),
            )
        for ((reason, event) in expected) {
            start()
            session.callbacks.failed(reason)
            assertEquals(event, events.last())
            assertEquals(1, session.closes)
        }
    }

    @Test fun invalidCommandOrNativePayloadNeverCrossesTheOwnedBoundary() {
        assertTrue(runtime.execute(command.copy(payload = emptyList())))
        assertEquals(0, sessions.size)
        assertEquals(Event.HardwareError("direct_invalid_preparation", "Direct"), events.last())
        start()
        session.callbacks.received(ByteArray(DirectFrame.MAX_PAYLOAD + 1))
        assertEquals(Event.HardwareError("direct_invalid_payload", "Direct"), events.last())
        start()
        session.callbacks.received(byteArrayOf())
        assertEquals(Event.HardwareError("direct_invalid_payload", "Direct"), events.last())
        assertEquals(0, events.filterIsInstance<Event.DirectPayloadReceived>().size)
    }

    @Test fun unrelatedCommandsAndClosedRuntimeDoNotOpenNativeWork() {
        assertFalse(runtime.execute(Command.BleStopScanning))
        runtime.close()
        assertFalse(runtime.execute(command))
        assertEquals(0, sessions.size)
        assertTrue(events.isEmpty())
    }

    @Test fun reentrantReplacementCannotAcquireWhilePreviousCleanupIsInProgress() {
        start()
        session.onClose = { start() }
        session.callbacks.received(byteArrayOf(1))
        assertEquals(1, sessions.size)
        assertEquals(listOf(Event.HardwareError("direct_capacity_exhausted", "Direct")), events)
        start()
        assertEquals(2, sessions.size)
        session.callbacks.received(byteArrayOf(2))
        assertEquals(Event.DirectPayloadReceived(listOf(2u)), events.last())
    }

    @Test fun concurrentReplacementCannotAcquireWhileNativeCloseIsBlocked() {
        start()
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        session.onClose = {
            closing.countDown()
            release.await()
        }
        val old = session
        val completion = FutureTask { old.callbacks.received(byteArrayOf(1)) }
        Thread(completion).start()
        try {
            assertTrue(closing.await(2, TimeUnit.SECONDS))
            start()
            assertEquals(1, sessions.size)
            assertEquals(listOf(Event.HardwareError("direct_capacity_exhausted", "Direct")), events)
        } finally {
            release.countDown()
            completion.get(2, TimeUnit.SECONDS)
        }
        assertEquals(1, old.closes)
        start()
        assertEquals(2, sessions.size)
    }
}
