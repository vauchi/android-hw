// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NfcHceRegistryTest {
    private val leases = mutableListOf<NfcHceChannel>()
    private val received = mutableListOf<ByteArray>()
    private val failures = mutableListOf<NfcFailure>()
    private val replies = mutableListOf<ByteArray>()

    private fun open(): NfcHceChannel = requireNotNull(NfcHceRegistry.open(received::add, failures::add)).also(leases::add)

    @After
    fun releaseChannels() {
        leases.forEach { it.close() }
    }

    @Test
    fun rawCommandsAndPreparedResponsesCrossTheOsBoundaryVerbatim() {
        val channel = open()
        val select = byteArrayOf(0, 0xa4.toByte(), 4, 0, 1, 0x42)
        assertTrue(NfcHceRegistry.receive(Any(), select, replies::add))
        select.fill(7)
        assertArrayEquals(byteArrayOf(0, 0xa4.toByte(), 4, 0, 1, 0x42), received.single())
        assertTrue(replies.isEmpty())
        val prepared = byteArrayOf(9, 0x69, 0x85.toByte())
        channel.respond(listOf(prepared))
        prepared.fill(8)
        assertArrayEquals(byteArrayOf(9, 0x69, 0x85.toByte()), replies.single())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun registeringAnotherHostCannotStealAnActiveChannel() {
        val first = open()
        assertNull(NfcHceRegistry.open({}, {}))
        first.close()
        val second = open()
        first.close()
        assertTrue(NfcHceRegistry.receive(Any(), byteArrayOf(1), replies::add))
        second.respond(listOf(byteArrayOf(2)))
        assertArrayEquals(byteArrayOf(2), replies.single())
    }

    @Test
    fun closingAbandonsPendingResponsesAndPreventsLateNativeWork() {
        val channel = open()
        assertTrue(NfcHceRegistry.receive(Any(), byteArrayOf(1), replies::add))
        channel.close()
        channel.respond(listOf(byteArrayOf(2)))
        assertFalse(NfcHceRegistry.receive(Any(), byteArrayOf(3), replies::add))
        assertTrue(replies.isEmpty())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun onlyTheServiceOwningTheCurrentTapCanReportItsDeactivation() {
        val channel = open()
        val owner = Any()
        NfcHceRegistry.receive(owner, byteArrayOf(1), replies::add)
        NfcHceRegistry.deactivate(Any())
        assertTrue(failures.isEmpty())
        channel.respond(listOf(byteArrayOf(2)))
        NfcHceRegistry.deactivate(owner)
        assertEquals(listOf(NfcFailure.Io), failures)
        assertFalse(NfcHceRegistry.receive(owner, byteArrayOf(3), replies::add))
    }

    @Test
    fun overlappingCommandsFailWithoutReplacingTheWaitingReply() {
        val channel = open()
        val owner = Any()
        NfcHceRegistry.receive(owner, byteArrayOf(1), replies::add)
        NfcHceRegistry.receive(owner, byteArrayOf(2), replies::add)
        channel.respond(listOf(byteArrayOf(3)))
        assertEquals(1, received.size)
        assertEquals(listOf(NfcFailure.Io), failures)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun multiplePreparedRepliesCannotSatisfyOneOsRequest() {
        val channel = open()
        NfcHceRegistry.receive(Any(), byteArrayOf(1), replies::add)
        channel.respond(listOf(byteArrayOf(2), byteArrayOf(3)))
        assertEquals(listOf(NfcFailure.InvalidFrame), failures)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun oversizedInboundFramesAreRejectedBeforeCopyingOrCallingCore() {
        open()
        NfcHceRegistry.receive(Any(), ByteArray(65545), replies::add)
        assertTrue(received.isEmpty())
        assertEquals(listOf(NfcFailure.InvalidFrame), failures)
        assertNotNull(NfcHceRegistry.open({}, {}).also { it?.let(leases::add) })
    }
}
