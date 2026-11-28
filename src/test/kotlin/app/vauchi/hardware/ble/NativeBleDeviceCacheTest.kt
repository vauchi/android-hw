// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter

// Feature: contact_exchange.feature @exchange — retain bounded native scan handles.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class NativeBleDeviceCacheTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()

    private fun device(address: String) =
        run {
            ShadowBluetoothAdapter.setIsBluetoothSupported(true)
            (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.getRemoteDevice(address)
        }

    private val first = "12:34:56:78:9A:BC"
    private val second = "22:22:22:22:22:22"
    private val third = "33:33:33:33:33:33"

    @Test
    fun lookupReturnsTheActualScannedHandleWithCaseInsensitiveRouting() {
        val cache = NativeBleDeviceCache(1)
        val native = device(first)
        assertTrue(cache.remember(first, native))
        assertSame(native, cache.find(first.lowercase()))
        val updated = device(first)
        assertTrue(cache.remember(first.lowercase(), updated))
        assertSame(updated, cache.find(first))
    }

    @Test
    fun recentLookupProtectsItsHandleWhenTheRetentionBudgetEvictsAnother() {
        val cache = NativeBleDeviceCache(2)
        val a = device(first)
        val b = device(second)
        val c = device(third)
        assertTrue(cache.remember(first, a))
        assertTrue(cache.remember(second, b))
        assertSame(a, cache.find(first))
        assertTrue(cache.remember(third, c))
        assertNull(cache.find(second))
        assertSame(a, cache.find(first))
        assertSame(c, cache.find(third))
    }

    @Test
    fun clearReleasesRetainedHandlesButAllowsTheNextScan() {
        val cache = NativeBleDeviceCache(1)
        assertTrue(cache.remember(first, device(first)))
        cache.clear()
        assertNull(cache.find(first))
        val next = device(second)
        assertTrue(cache.remember(second, next))
        assertSame(next, cache.find(second))
    }

    @Test
    fun closeFencesLookupAndFutureRetention() {
        val cache = NativeBleDeviceCache(1)
        assertTrue(cache.remember(first, device(first)))
        cache.close()
        cache.close()
        assertNull(cache.find(first))
        assertFalse(cache.remember(second, device(second)))
        cache.clear()
        assertNull(cache.find(second))
    }

    @Test
    fun malformedNativeIdsCannotDisplaceAnAlreadyRetainedHandle() {
        val cache = NativeBleDeviceCache(1)
        val native = device(first)
        assertTrue(cache.remember(first, native))
        for (id in listOf("", "a".repeat(129), "é".repeat(100), "native\u0000peer")) {
            assertFalse(cache.remember(id, device(second)))
            assertNull(cache.find(id))
            assertSame(native, cache.find(first))
        }
    }

    @Test
    fun invalidRetentionBudgetsAreRejectedBeforeNativeHandlesAreStored() {
        for (limit in listOf(-1, 0, 4097, Int.MAX_VALUE)) {
            assertEquals(
                "invalid BLE native-device budget",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeBleDeviceCache(limit)
                }.message,
            )
        }
        assertNull(NativeBleDeviceCache(4096).find(first))
    }
}
