// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.BleLinkDirection
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.ble.BlePeripheralDevice
import app.vauchi.hardware.ble.BlePeripheralManager
import app.vauchi.hardware.ble.PreparedBleFixtures
import app.vauchi.hardware.camera.CameraPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import java.util.UUID
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange — hardware owner admits peripheral events.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BlePeripheralDevice::class, BlePeripheralManager::class])
class AndroidHardwareBleTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val events = mutableListOf<Event>()

    private fun owner(accept: Boolean = true) =
        AndroidHardwareExecutor(
            application,
            CameraPort { _, _ -> error("camera not requested") },
            Executor(Runnable::run),
        ) {
            if (accept) events.add(it)
            accept
        }

    @Test
    fun unavailablePeripheralIsHandledAndAdmittedThroughTheHardwareOwner() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        owner().use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            assertEquals(listOf(Event.HardwareUnavailable("BLE")), events)
            assertTrue(it.execute(Command.BleStopAdvertising))
        }
    }

    @Test
    fun refusingPeripheralAdmissionClosesTheOwnerBeforeAnotherCommandCanRun() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        owner(accept = false).use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            assertFalse(it.execute(Command.BleStopAdvertising))
            assertEquals(emptyList<Event>(), events)
        }
    }

    @Test
    fun anAbsentPreparationIsAnExplicitErrorAndCannotInvokeNativeAcquisition() {
        owner().use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral().copy(prepared = null)))
            assertEquals(listOf(Event.HardwareError("ble_invalid_preparation", "BLE")), events)
        }
    }

    private fun configureRadio(): BluetoothAdapter {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        val adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true)
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        BlePeripheralDevice.reset()
        BlePeripheralManager.acquired = null
        return adapter
    }

    @Test
    fun registeredNativeServerDeliversReadinessAndOwnedDataThroughTheOwner() {
        val adapter = configureRadio()
        owner().use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            val server = requireNotNull(BlePeripheralManager.acquired)
            val callback = shadowOf(server).gattServerCallback
            val service = server.services.single()
            val characteristic = service.characteristics.single()
            val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
            callback.onServiceAdded(0, service)
            callback.onConnectionStateChange(device, 0, 2)
            callback.onDescriptorWriteRequest(device, 1, characteristic.descriptors.single(), false, true, 0, byteArrayOf(1, 0))
            val bytes = byteArrayOf(7, 8)
            callback.onCharacteristicWriteRequest(device, 2, characteristic, false, true, 0, bytes)
            bytes.fill(99)
            assertEquals(emptyList<Event>(), events)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                listOf(
                    Event.BleConnected(device.address, BleLinkDirection.Inbound),
                    Event.BleGattReady(device.address),
                    Event.BleCharacteristicNotified(
                        deviceId = device.address,
                        direction = BleLinkDirection.Inbound,
                        uuid = characteristic.uuid.toString(),
                        data = listOf(7u, 8u),
                    ),
                ),
                events,
            )
            assertEquals(1, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
        }
    }

    @Test
    fun stopAndCloseFenceNativeCallbacksAlreadyQueuedForTheOwner() {
        val adapter = configureRadio()
        val device = adapter.getRemoteDevice("12:34:56:78:9A:BC")
        for (stop in listOf(true, false)) {
            events.clear()
            owner().use {
                assertTrue(it.execute(PreparedBleFixtures.peripheral()))
                val server = requireNotNull(BlePeripheralManager.acquired)
                val callback = shadowOf(server).gattServerCallback
                callback.onServiceAdded(0, server.services.single())
                callback.onConnectionStateChange(device, 0, 2)
                if (stop) assertTrue(it.execute(Command.BleStopAdvertising)) else it.close()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(emptyList<Event>(), events)
                assertTrue(shadowOf(server).isClosed)
                assertEquals(0, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
            }
        }
    }

    @Test
    fun aRetiredNativeCompletionCannotFailAnotherPeersActiveNotification() {
        val adapter = configureRadio()
        owner().use { hardware ->
            assertTrue(hardware.execute(PreparedBleFixtures.peripheral()))
            val server = requireNotNull(BlePeripheralManager.acquired)
            val callback = shadowOf(server).gattServerCallback
            val characteristic =
                server.services
                    .single()
                    .characteristics
                    .single()
            val first = adapter.getRemoteDevice("12:34:56:78:9A:BC")
            val second = adapter.getRemoteDevice("22:22:22:22:22:22")
            callback.onConnectionStateChange(first, 0, 2)
            callback.onConnectionStateChange(second, 0, 2)
            val main = shadowOf(Looper.getMainLooper())
            main.idle()

            fun write(
                address: String,
                byte: UByte,
            ) = hardware.execute(
                Command.BleWriteCharacteristic(
                    deviceId = address,
                    direction = BleLinkDirection.Inbound,
                    uuid = characteristic.uuid.toString(),
                    data = listOf(byte),
                ),
            )
            assertTrue(write(first.address, 1u))
            assertTrue(write(second.address, 2u))
            callback.onConnectionStateChange(first, 0, 0)
            main.idle()
            assertEquals(2, BlePeripheralDevice.notifications.size)
            callback.onNotificationSent(first, 257)
            main.idle()
            assertTrue(write(second.address, 3u))
            assertEquals(2, BlePeripheralDevice.notifications.size)
            callback.onNotificationSent(second, 0)
            main.idle()
            assertEquals(listOf(listOf(1), listOf(2), listOf(3)), BlePeripheralDevice.notifications.map { bytes -> bytes.map(Byte::toInt) })
            assertEquals(emptyList<Event.HardwareError>(), events.filterIsInstance<Event.HardwareError>())
        }
    }
}
