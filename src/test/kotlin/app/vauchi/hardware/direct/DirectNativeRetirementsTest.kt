// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — visible native retirement and fail-closed waits.
class DirectNativeRetirementsTest {
    @Test fun aFailedResourceDoesNotPreventTheRemainingOwnedCleanup() {
        val faulted = AtomicBoolean()
        val secondClosed = AtomicBoolean()
        val owner = DirectNativeRetirements { faulted.set(true) }
        val retiring =
            owner.retire(
                listOf(
                    AutoCloseable { throw IOException("private native state") },
                    AutoCloseable { secondClosed.set(true) },
                ),
            )
        assertFalse(owner.release(retiring))
        owner.await()
        assertTrue(faulted.get())
        assertTrue(secondClosed.get())
    }

    @Test fun recursiveWaitingFailsClosedAndStillFinishesTheOuterRetirement() {
        val faulted = AtomicBoolean()
        val owner = DirectNativeRetirements { faulted.set(true) }
        val retiring = owner.retire(listOf(AutoCloseable { owner.await() }))
        assertFalse(owner.release(retiring))
        owner.await()
        assertTrue(faulted.get())
    }

    @Test fun interruptionRecordsAFaultAndPreservesTheCallersInterrupt() {
        val faulted = AtomicBoolean()
        val owner = DirectNativeRetirements { faulted.set(true) }
        val retiring = owner.retire(listOf(AutoCloseable { }))
        val entered = CountDownLatch(1)
        val waiter =
            FutureTask {
                entered.countDown()
                val error = assertThrows(DirectSessionCleanupException::class.java) { owner.await() }
                assertEquals("direct_cleanup_failed", error.message)
                Thread.currentThread().isInterrupted
            }
        val thread = Thread(waiter)
        thread.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            thread.interrupt()
            assertTrue(waiter.get(2, TimeUnit.SECONDS))
            assertTrue(faulted.get())
        } finally {
            owner.release(retiring)
        }
        owner.await()
    }
}
