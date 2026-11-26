// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class NfcRuntimeTest {
    private class Session(
        val onApdu: (ByteArray) -> Unit,
        val onFailure: (NfcFailure) -> Unit,
    ) : NfcSession {
        var initial: List<ByteArray>? = null
        val sent = mutableListOf<List<ByteArray>>()
        var closes = 0
        var startFailure: Exception? = null
        var cleanupFailure = false

        override fun start(apdus: List<ByteArray>) {
            initial = apdus
            startFailure?.let { throw it }
        }

        override fun send(apdus: List<ByteArray>) {
            sent.add(apdus)
        }

        override fun close() {
            closes++
            if (cleanupFailure) throw IllegalStateException("private native state")
        }
    }

    private val sessions = mutableListOf<Session>()
    private val pending = ArrayDeque<Runnable>()
    private val events = mutableListOf<Event>()
    private var onCreate: (Session) -> Unit = {}
    private val runtime =
        NfcRuntime(
            NfcPlatform { apdu, failure ->
                Session(apdu, failure).also {
                    sessions.add(it)
                    onCreate(it)
                }
            },
            Executor(pending::addLast),
            events::add,
        )

    private fun bytes(vararg values: Int): List<UByte> = values.map(Int::toUByte)

    private fun activate(apdus: List<List<UByte>> = listOf(bytes(0, 0xa4, 4, 0))) =
        runtime.execute(Command.NfcActivate(apdus = apdus, payload = bytes(42)))

    private fun deliver() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }

    @Test
    fun forwardsOnlyCorePreparedFramesWithoutFramingOrStatusInterpretation() {
        val first = bytes(0, 0xa4, 4, 0).toMutableList()
        assertTrue(activate(listOf(first, bytes(0x10, 0xe0, 0, 0, 1, 255))))
        first[0] = 99u
        assertEquals(
            listOf(listOf(0, 164, 4, 0), listOf(16, 224, 0, 0, 1, 255)),
            sessions.single().initial!!.map { frame -> frame.map { it.toInt() and 255 } },
        )
        assertTrue(runtime.execute(Command.NfcSendApdu(apdus = listOf(bytes(0x69, 0x85)), data = bytes(77))))
        assertEquals(
            listOf(105, 133),
            sessions
                .single()
                .sent
                .single()
                .single()
                .map { it.toInt() and 255 },
        )
        val response = byteArrayOf(7, 0x90.toByte(), 0)
        sessions.single().onApdu(response)
        response.fill(42)
        deliver()
        assertEquals(listOf(Event.NfcApduReceived(bytes(7, 0x90, 0))), events)
        runtime.close()
    }

    @Test
    fun anEmptyPreparedFrameListRegistersTheResponderWithoutLegacyPayloadFraming() {
        activate(emptyList())
        assertEquals(emptyList<ByteArray>(), sessions.single().initial)
        runtime.close()
    }

    @Test
    fun deactivateDropsBothQueuedAndLateCallbacksAndReleasesOnce() {
        activate()
        val session = sessions.single()
        session.onApdu(byteArrayOf(1))
        runtime.execute(Command.NfcDeactivate)
        runtime.execute(Command.NfcDeactivate)
        session.onApdu(byteArrayOf(2))
        session.onFailure(NfcFailure.Io)
        deliver()
        assertTrue(events.isEmpty())
        assertEquals(1, session.closes)
        runtime.close()
    }

    @Test
    fun replacementOwnsOnlyItsNewSessionAndIgnoresOldFailures() {
        activate()
        val old = sessions.single()
        activate(emptyList())
        old.onFailure(NfcFailure.Denied)
        sessions.last().onApdu(byteArrayOf(8))
        deliver()
        assertEquals(1, old.closes)
        assertEquals(listOf(Event.NfcApduReceived(bytes(8))), events)
        runtime.close()
        assertEquals(1, sessions.last().closes)
    }

    @Test
    fun anAcquisitionCompletedAfterCloseIsReleasedWithoutStarting() {
        onCreate = { runtime.close() }
        activate()
        assertEquals(1, sessions.single().closes)
        assertEquals(null, sessions.single().initial)
        assertFalse(runtime.execute(Command.NfcDeactivate))
    }

    @Test
    fun partialStartFailureReleasesAndDoesNotExposeNativeErrorMessages() {
        onCreate = { it.startFailure = IllegalStateException("private native state") }
        activate()
        deliver()
        assertEquals(1, sessions.single().closes)
        assertEquals(listOf(Event.HardwareError(error = "nfc_io_failed", transport = "nfc")), events)
        runtime.close()
        assertEquals(1, sessions.single().closes)
    }

    @Test
    fun malformedOrOversizedNativeWorkFailsWithinTheAllocationBudget() {
        activate(List(1025) { bytes(1) })
        deliver()
        assertTrue(sessions.isEmpty())
        assertEquals(listOf(Event.HardwareError(error = "nfc_invalid_frame", transport = "nfc")), events)
        events.clear()
        activate()
        sessions.single().onApdu(ByteArray(65545))
        deliver()
        assertEquals(listOf(Event.HardwareError(error = "nfc_invalid_frame", transport = "nfc")), events)
        assertEquals(1, sessions.single().closes)
        runtime.close()
    }

    @Test
    fun errorsRemainTypedAndDoNotLeaveAnActiveNativeSession() {
        activate()
        sessions.single().onFailure(NfcFailure.Denied)
        deliver()
        assertEquals(listOf(Event.PermissionDenied("nfc")), events)
        assertEquals(1, sessions.single().closes)
        assertFalse(runtime.execute(Command.AudioStop))
        runtime.close()
    }

    @Test
    fun cleanupFailureOnDeactivateIsReportedWithoutRevivingOldCallbacks() {
        activate()
        val session = sessions.single()
        session.cleanupFailure = true
        session.onApdu(byteArrayOf(8))
        runtime.execute(Command.NfcDeactivate)
        deliver()
        assertEquals(listOf(Event.HardwareError(error = "nfc_cleanup_failed", transport = "nfc")), events)
        assertEquals(1, session.closes)
        runtime.close()
    }

    @Test
    fun rejectsAnOversizedAggregateBeforeAcquiringNativeResources() {
        activate(List(17) { List(65544) { 1u.toUByte() } })
        deliver()
        assertTrue(sessions.isEmpty())
        assertEquals(listOf(Event.HardwareError(error = "nfc_invalid_frame", transport = "nfc")), events)
        runtime.close()
    }

    @Test
    fun synchronousFailureBeforeAcquisitionReturnsReleasesTheLateLease() {
        onCreate = { it.onFailure(NfcFailure.Unavailable) }
        activate()
        deliver()
        assertEquals(null, sessions.single().initial)
        assertEquals(1, sessions.single().closes)
        assertEquals(listOf(Event.HardwareUnavailable("nfc")), events)
        runtime.close()
    }
}
