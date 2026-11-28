// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.BleLinkDirection
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.ble.BleCentralDevice
import app.vauchi.hardware.ble.BleCentralGatt
import app.vauchi.hardware.ble.NativeBleCentralProfile
import app.vauchi.hardware.ble.PreparedBleFixtures
import app.vauchi.hardware.camera.CameraPort
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange — central commands through the hardware owner.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BleCentralDevice::class, BleCentralGatt::class])
class AndroidHardwareBleCentralTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val command = PreparedBleFixtures.central().copy(deviceId = "12:34:56:78:9A:BC")
    private val profile = NativeBleCentralProfile.from(command)
    private val events = mutableListOf<Event>()
    private val service = BluetoothGattService(profile.service, 0)
    private val characteristic = BluetoothGattCharacteristic(profile.requiredCharacteristics.single(), 2 or 8 or 16, 0)
    private val descriptor = BluetoothGattDescriptor(profile.subscriptions.single().descriptor, 0)
    private val gatt get() = requireNotNull(BleCentralDevice.acquired)
    private val callback get() = shadowOf(gatt).gattCallback

    @Before fun configureRadio() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        val adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        characteristic.addDescriptor(descriptor)
        service.addCharacteristic(characteristic)
        BleCentralGatt.reset()
        BleCentralDevice.acquired = null
    }

    private fun owner(accept: Boolean = true) =
        AndroidHardwareExecutor(
            application,
            CameraPort { _, _ -> error("camera not requested") },
            Executor(Runnable::run),
        ) {
            if (accept) events.add(it)
            accept
        }

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    private fun discover(owner: AndroidHardwareExecutor) {
        assertTrue(owner.execute(command))
        shadowOf(gatt).addDiscoverableService(service)
        callback.onConnectionStateChange(gatt, 0, 2)
        drain()
        callback.onMtuChanged(gatt, 247, 0)
        drain()
    }

    @Test fun nativeSetupAndQueuedWriteReachThePublicOwnerWithPreparedValues() {
        owner().use { owner ->
            assertTrue(owner.execute(command))
            assertSame(application, BleCentralDevice.context)
            assertEquals(false, BleCentralDevice.autoConnect)
            assertEquals(BluetoothDevice.TRANSPORT_LE, BleCentralDevice.transport)
            shadowOf(gatt).addDiscoverableService(service)
            assertTrue(
                owner.execute(
                    Command.BleWriteCharacteristic(
                        listOf(7u, 8u),
                        command.deviceId,
                        BleLinkDirection.Outbound,
                        characteristic.uuid.toString(),
                    ),
                ),
            )
            assertEquals(0, BleCentralGatt.writes.size)
            callback.onConnectionStateChange(gatt, 0, 2)
            drain()
            assertEquals(listOf(247), BleCentralGatt.mtuRequests)
            callback.onMtuChanged(gatt, 240, 0)
            drain()
            assertEquals(1, BleCentralGatt.descriptors.size)
            assertArrayEquals(byteArrayOf(1, 0), BleCentralGatt.descriptors.single())
            assertEquals(0, events.filterIsInstance<Event.BleConnected>().size)
            callback.onDescriptorWrite(gatt, descriptor, 0)
            drain()
            assertEquals(
                listOf(
                    Event.BleMtuNegotiated(command.deviceId, 240u),
                    Event.BleGattReady(command.deviceId),
                    Event.BleConnected(command.deviceId, BleLinkDirection.Outbound),
                ),
                events,
            )
            assertEquals(2, BleCentralGatt.writes.single().first)
            assertArrayEquals(byteArrayOf(7, 8), BleCentralGatt.writes.single().second)
            callback.onCharacteristicWrite(gatt, characteristic, 0)
            drain()
        }
        drain()
        assertEquals(1, BleCentralGatt.closes)
        assertEquals(1, BleCentralGatt.disconnects)
    }

    @Test fun unavailableCentralAndRefusedAdmissionCloseThroughTheSameOwner() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        owner().use {
            assertTrue(it.execute(command))
            assertEquals(listOf(Event.HardwareUnavailable("BLE")), events)
            assertNull(BleCentralDevice.acquired)
        }
        owner(false).use {
            assertTrue(it.execute(command))
            assertFalse(it.execute(command))
        }
    }

    @Test fun missingPreparationReportsAnErrorBeforeNativeAcquisition() {
        owner().use {
            assertTrue(it.execute(command.copy(prepared = null)))
            assertEquals(listOf(Event.HardwareError("ble_invalid_preparation", "BLE")), events)
            assertNull(BleCentralDevice.acquired)
        }
    }

    @Test fun ownerCloseFencesQueuedNativeCallbacksAndReleasesGattExactlyOnce() {
        val owner = owner()
        discover(owner)
        val baseline = events.toList()
        callback.onDescriptorWrite(gatt, descriptor, 0)
        owner.close()
        drain()
        callback.onConnectionStateChange(gatt, 0, 2)
        drain()
        assertEquals(baseline, events)
        assertFalse(owner.execute(command))
        assertEquals(1, BleCentralGatt.closes)
        owner.close()
        assertEquals(1, BleCentralGatt.closes)
    }
}
