// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

// Feature: contact_exchange.feature @exchange — execute supplied native retry delays.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidBleGattSchedulerTest {
    @Test
    fun delayedWorkRunsOnlyAfterTheSuppliedInterval() {
        var calls = 0
        AndroidBleGattScheduler().schedule(7) { calls++ }.use {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6))
            assertEquals(0, calls)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            assertEquals(1, calls)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            assertEquals(1, calls)
        }
    }

    @Test
    fun closingALeaseCancelsOnlyItsRunnableAndIsIdempotent() {
        var cancelled = 0
        var retained = 0
        val scheduler = AndroidBleGattScheduler()
        val lease = scheduler.schedule(5) { cancelled++ }
        scheduler.schedule(5) { retained++ }
        lease.close()
        lease.close()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
        assertEquals(0, cancelled)
        assertEquals(1, retained)
    }

    @Test
    fun zeroIsAsynchronousAndUnsignedDelayRangeIsPreserved() {
        var calls = 0
        val scheduler = AndroidBleGattScheduler()
        scheduler.schedule(0) { calls++ }
        assertEquals(0, calls)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls)
        scheduler.schedule(4294967295L) { calls++ }.use {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4294967294L))
            assertEquals(1, calls)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            assertEquals(2, calls)
        }
        assertThrows(IllegalArgumentException::class.java) { scheduler.schedule(-1) {} }
        assertThrows(IllegalArgumentException::class.java) { scheduler.schedule(4294967296L) {} }
    }
}
