// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_exchange.feature @exchange — bound pending native NSD operations.
class DirectNsdSlotsTest {
    @Test fun aReservationRemainsExclusiveUntilItsTerminalNativeCallback() {
        val slot = DirectNsdSlot()
        val pending = requireNotNull(slot.acquire())
        assertTrue(pending.isCurrent())
        assertNull(slot.acquire())
        assertTrue(pending.finish())
        assertFalse(pending.isCurrent())
        assertNotNull(slot.acquire())
    }

    @Test fun duplicateOrStaleCallbacksCannotReleaseANewerReservation() {
        val slot = DirectNsdSlot()
        val old = requireNotNull(slot.acquire())
        assertTrue(old.finish())
        val replacement = requireNotNull(slot.acquire())
        assertFalse(old.finish())
        assertTrue(replacement.isCurrent())
        assertNull(slot.acquire())
        assertTrue(replacement.finish())
    }

    @Test fun nativeDiscoveryRegistrationAndResolutionHaveIndependentBudgets() {
        val slots = DirectNsdSlots()
        val discovery = requireNotNull(slots.discovery.acquire())
        val registration = requireNotNull(slots.registration.acquire())
        val resolution = requireNotNull(slots.resolution.acquire())
        val multicast = requireNotNull(slots.multicast.acquire())
        assertNull(slots.discovery.acquire())
        assertNull(slots.registration.acquire())
        assertNull(slots.resolution.acquire())
        assertNull(slots.multicast.acquire())
        assertTrue(discovery.finish())
        assertNotNull(slots.discovery.acquire())
        assertTrue(registration.isCurrent())
        assertTrue(resolution.isCurrent())
        assertTrue(multicast.isCurrent())
    }

    @Test fun concurrentOwnersCannotOverbookTheNativeSlot() {
        val slot = DirectNsdSlot()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val attempts =
                (0 until 16).map {
                    executor.submit<DirectNsdSlot.Ticket?> {
                        start.await()
                        slot.acquire()
                    }
                }
            start.countDown()
            val accepted = attempts.mapNotNull { it.get(2, TimeUnit.SECONDS) }
            assertEquals(1, accepted.size)
            assertTrue(accepted.single().finish())
            assertNotNull(slot.acquire())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun cleanupFailureFencesAcquisitionUntilTheNativeOperationIsKnownGone() {
        val slot = DirectNsdSlot()
        val pending = requireNotNull(slot.acquire())
        assertTrue(pending.markCleanupFailure())
        assertFalse(pending.markCleanupFailure())
        org.junit.Assert.assertThrows(DirectDiscoveryCleanupException::class.java) { slot.acquire() }
        assertTrue(pending.finish())
        assertNotNull(slot.acquire())
    }

    @Test fun aStaleCleanupFailureCannotPoisonTheReplacement() {
        val slot = DirectNsdSlot()
        val old = requireNotNull(slot.acquire())
        assertTrue(old.finish())
        val replacement = requireNotNull(slot.acquire())
        assertFalse(old.markCleanupFailure())
        assertNull(slot.acquire())
        assertTrue(replacement.isCurrent())
    }
}
