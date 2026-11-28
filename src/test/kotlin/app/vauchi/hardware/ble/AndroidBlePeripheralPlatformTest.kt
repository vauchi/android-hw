// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// Feature: contact_exchange.feature @exchange — execute the supplied peripheral profile.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BlePeripheralDevice::class, BlePeripheralAdvertiser::class])
class AndroidBlePeripheralPlatformTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val tasks = ArrayDeque<Runnable>()
    private val observed = mutableListOf<String>()
    private val values = mutableListOf<ByteArray>()
    private val profile = NativeBlePeripheralProfile.from(PreparedBleFixtures.peripheral())
    private lateinit var adapter: BluetoothAdapter
    private lateinit var server: BluetoothGattServer
    private lateinit var session: BlePeripheralSession
    private var acquisitions = 0
    private val characteristic get() = profile.service.characteristics.single()
    private val descriptor get() = characteristic.descriptors.single()
    private val device get() = adapter.getRemoteDevice("12:34:56:78:9A:BC")
    private val nativeCallback get() = shadowOf(server).gattServerCallback
    private val callbacks =
        object : BlePeripheralCallbacks {
            override fun serviceAdded(success: Boolean) {
                observed.add("service:$success")
            }

            override fun connected(deviceId: String) {
                observed.add("connected:$deviceId")
            }

            override fun disconnected(
                deviceId: String,
                status: Int,
            ) {
                observed.add("disconnected:$deviceId:$status")
            }

            override fun received(
                deviceId: String,
                uuid: UUID,
                value: ByteArray,
            ) {
                observed.add("received:$deviceId:$uuid")
                values.add(value)
            }

            override fun descriptorWritten(
                deviceId: String,
                characteristic: UUID,
                descriptor: UUID,
                value: ByteArray,
            ) {
                observed.add("descriptor:$deviceId")
                values.add(value)
            }

            override fun mtuChanged(
                deviceId: String,
                mtu: Int,
            ) {
                observed.add("mtu:$mtu")
            }

            override fun notificationSent(
                deviceId: String,
                success: Boolean,
            ) {
                observed.add("sent:$success")
            }

            override fun failure(reason: BlePeripheralFailure) {
                observed.add("failure:$reason")
            }
        }

    @Before
    fun configureRadio() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true)
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        BlePeripheralDevice.reset()
        BlePeripheralAdvertiser.callback = null
    }

    private fun platform(limits: BlePeripheralLimits = BlePeripheralLimits()) =
        AndroidBlePeripheralPlatform(
            application,
            limits,
            Executor(tasks::addLast),
        ) { manager, context, callback ->
            acquisitions++
            manager.openGattServer(context, callback)?.also { server = it }
        }

    private fun open(limits: BlePeripheralLimits = BlePeripheralLimits()) {
        session = requireNotNull(platform(limits).open(profile, callbacks))
        assertTrue(session.start())
    }

    private fun drain() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    private fun connected() {
        nativeCallback.onConnectionStateChange(device, BluetoothGatt.GATT_SUCCESS, 2)
        drain()
    }

    @Test
    fun nativeServiceRegistrationPrecedesAdvertisingAndIsAsynchronous() {
        open()
        assertEquals(listOf(profile.service), server.services)
        val advertiser = shadowOf(adapter.bluetoothLeAdvertiser)
        assertEquals(0, advertiser.advertisementRequestCount)
        nativeCallback.onServiceAdded(BluetoothGatt.GATT_SUCCESS, profile.service)
        assertEquals(emptyList<String>(), observed)
        drain()
        assertEquals(listOf("service:true"), observed)
        session.advertise()
        assertEquals(1, advertiser.advertisementRequestCount)
        assertEquals(profile.advertisement.serviceUuids, advertiser.lastAdvertisingData.serviceUuids)
    }

    @Test
    fun disabledOrMissingRadioDoesNotAcquireAnyGattResource() {
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        assertNull(platform().open(profile, callbacks))
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        assertNull(platform().open(profile, callbacks))
        assertEquals(0, acquisitions)
    }

    @Test
    fun permissionsAreCheckedBeforeAcquisitionAndAgainBeforeCallbacks() {
        if (Build.VERSION.SDK_INT >= 31) {
            shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
            assertThrows(SecurityException::class.java) { platform().open(profile, callbacks) }
            assertEquals(0, acquisitions)
            shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        open()
        if (Build.VERSION.SDK_INT >= 31) shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        nativeCallback.onConnectionStateChange(device, BluetoothGatt.GATT_SUCCESS, 2)
        drain()
        assertEquals(if (Build.VERSION.SDK_INT >= 31) listOf("failure:Denied") else listOf("connected:${device.address}"), observed)
    }

    @Test
    fun readResponsesKeepThePreparedInitialBytesAfterNativeValueChanges() {
        open()
        connected()
        observed.clear()
        @Suppress("DEPRECATION")
        characteristic.value = byteArrayOf(99)
        nativeCallback.onCharacteristicReadRequest(device, 5, 1, characteristic)
        drain()
        val response = BlePeripheralDevice.responses.single()
        assertEquals(5, response.request)
        assertEquals(BluetoothGatt.GATT_SUCCESS, response.status)
        assertEquals(1, response.offset)
        assertArrayEquals(byteArrayOf(1, 2, 3), response.value)
        assertEquals(emptyList<String>(), observed)
    }

    @Test
    fun rawWritesAreOwnedBeforeCallbackAdmissionAndAcknowledgedBeforeDelivery() {
        open()
        connected()
        observed.clear()
        val bytes = byteArrayOf(7, 8)
        nativeCallback.onCharacteristicWriteRequest(device, 7, characteristic, false, true, 0, bytes)
        bytes[0] = 99
        assertEquals(emptyList<String>(), observed)
        drain()
        assertEquals(listOf("received:${device.address}:${characteristic.uuid}"), observed)
        assertArrayEquals(byteArrayOf(7, 8), values.single())
        assertEquals(BluetoothGatt.GATT_SUCCESS, BlePeripheralDevice.responses.single().status)
    }

    @Test
    fun unsupportedQueuedWritesOffsetsAndOversizedAttributesNeverReachCore() {
        open()
        connected()
        observed.clear()
        nativeCallback.onCharacteristicWriteRequest(device, 1, characteristic, true, true, 0, byteArrayOf(1))
        nativeCallback.onCharacteristicWriteRequest(device, 2, characteristic, false, true, 1, byteArrayOf(1))
        nativeCallback.onCharacteristicWriteRequest(device, 3, characteristic, false, true, 0, ByteArray(513))
        drain()
        assertEquals(
            listOf(
                BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                BluetoothGatt.GATT_INVALID_OFFSET,
                BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH,
            ),
            BlePeripheralDevice.responses.map {
                it.status
            },
        )
        assertEquals(emptyList<String>(), observed)
        assertEquals(emptyList<ByteArray>(), values)
    }

    @Test
    fun descriptorWritesArePerLinkAndDoNotBecomeCharacteristicData() {
        open()
        connected()
        observed.clear()
        nativeCallback.onDescriptorWriteRequest(device, 1, descriptor, false, true, 0, byteArrayOf(1, 0))
        nativeCallback.onDescriptorReadRequest(device, 2, 0, descriptor)
        drain()
        assertEquals(listOf("descriptor:${device.address}"), observed)
        assertArrayEquals(byteArrayOf(1, 0), BlePeripheralDevice.responses.last().value)
        nativeCallback.onConnectionStateChange(device, 0, 0)
        drain()
        connected()
        nativeCallback.onDescriptorReadRequest(device, 3, 0, descriptor)
        drain()
        assertArrayEquals(byteArrayOf(0, 0), BlePeripheralDevice.responses.last().value)
    }

    @Test
    fun closeReleasesEachHandleOnceAndPurgesLateNativeCallbacks() {
        open()
        session.advertise()
        nativeCallback.onConnectionStateChange(device, 0, 2)
        session.close()
        session.close()
        drain()
        nativeCallback.onConnectionStateChange(device, 0, 2)
        drain()
        assertEquals(1, BlePeripheralDevice.closes)
        assertTrue(shadowOf(server).isClosed)
        assertEquals(0, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
        assertFalse(session.start())
        session.advertise()
        assertEquals(0, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
        assertEquals(emptyList<String>(), observed)
    }

    @Test
    fun notificationsUseBothAndroidOverloadsWithOwnedBytesAndAnExplicitResult() {
        open()
        connected()
        val bytes = byteArrayOf(4, 5)
        assertTrue(session.notifyCharacteristic(device.address.lowercase(), characteristic.uuid, bytes, false))
        bytes[0] = 99
        assertArrayEquals(byteArrayOf(4, 5), BlePeripheralDevice.notifications.single())
        BlePeripheralDevice.notificationAccepted = false
        assertFalse(session.notifyCharacteristic(device.address, characteristic.uuid, byteArrayOf(1), false))
        assertFalse(session.notifyCharacteristic("22:22:22:22:22:22", characteristic.uuid, byteArrayOf(1), false))
    }

    @Test
    fun failedNativeAcknowledgementDoesNotDeliverAnUnacknowledgedWrite() {
        open()
        connected()
        observed.clear()
        BlePeripheralDevice.responseAccepted = false
        nativeCallback.onCharacteristicWriteRequest(device, 1, characteristic, false, true, 0, byteArrayOf(7))
        drain()
        assertEquals(listOf("failure:Io"), observed)
        assertEquals(emptyList<ByteArray>(), values)
        assertTrue(shadowOf(server).isClosed)
    }

    @Test
    fun callbackFloodTerminatesWithOneBoundedFailure() {
        open(BlePeripheralLimits(callbackEvents = 2, callbackBytes = 512))
        repeat(20) { nativeCallback.onMtuChanged(device, 247) }
        assertEquals(1, tasks.size)
        drain()
        assertEquals(listOf("failure:Capacity"), observed)
        assertTrue(shadowOf(server).isClosed)
    }

    @Test
    fun peerLimitDisconnectsTheExcessNativeLinkWithoutPublishingIt() {
        open(BlePeripheralLimits(peers = 1))
        connected()
        observed.clear()
        val other = adapter.getRemoteDevice("22:22:22:22:22:22")
        nativeCallback.onConnectionStateChange(other, 0, 2)
        drain()
        assertTrue(shadowOf(server).isConnectionCancelled(other))
        assertEquals(emptyList<String>(), observed)
    }

    @Test
    fun notificationCompletionAfterDisconnectStillReleasesRuntimeQuarantine() {
        open()
        connected()
        nativeCallback.onConnectionStateChange(device, 0, 0)
        drain()
        observed.clear()
        nativeCallback.onNotificationSent(device, BluetoothGatt.GATT_SUCCESS)
        drain()
        assertEquals(listOf("sent:true"), observed)
    }

    @Test
    fun failedCleanupBeforeAttachmentPoisonsRuntimeAcquisition() {
        val events = mutableListOf<Event>()
        val platform =
            AndroidBlePeripheralPlatform(
                application,
                BlePeripheralLimits(),
                Executor { throw RejectedExecutionException("private executor state") },
            ) { manager, context, callback ->
                acquisitions++
                manager.openGattServer(context, callback)?.also {
                    server = it
                    BlePeripheralDevice.closeFails = true
                    callback.onMtuChanged(device, 247)
                }
            }
        val runtime =
            BlePeripheralRuntime(platform, { factory ->
                factory()?.let(events::add)
                null
            })
        runtime.use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            assertEquals(1, acquisitions)
            assertEquals(1, BlePeripheralDevice.closes)
            assertEquals(Event.HardwareError("ble_cleanup_failed", "BLE"), events.last())
        }
    }

    @Test
    fun rejectedServiceRegistrationHasOneTerminalOutcomeAndReleasesTheServer() {
        val events = mutableListOf<Event>()
        BlePeripheralDevice.serviceAccepted = false
        BlePeripheralRuntime(platform(), { factory ->
            factory()?.let(events::add)
            null
        }).use {
            assertTrue(it.execute(PreparedBleFixtures.peripheral()))
            drain()
            assertEquals(listOf(Event.HardwareError("ble_service_registration_failed", "BLE")), events)
            assertEquals(1, BlePeripheralDevice.closes)
            assertEquals(0, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
        }
        assertEquals(1, BlePeripheralDevice.closes)
    }

    @Test
    fun advertisingFailureAndRepeatedCallbacksReleaseTheExactHandlesOnce() {
        open()
        session.advertise()
        drain()
        observed.clear()
        val callback = requireNotNull(BlePeripheralAdvertiser.callback)
        callback.onStartFailure(3)
        callback.onStartFailure(3)
        drain()
        assertEquals(listOf("failure:Io"), observed)
        assertEquals(1, BlePeripheralDevice.closes)
        assertEquals(0, shadowOf(adapter.bluetoothLeAdvertiser).advertisementRequestCount)
        session.close()
        assertEquals(1, BlePeripheralDevice.closes)
    }

    @Test
    fun earlyExecutorFailureClosesALateAcquisitionWithoutStartingIt() {
        val platform =
            AndroidBlePeripheralPlatform(
                application,
                BlePeripheralLimits(),
                Executor { throw RejectedExecutionException("private executor state") },
            ) { manager, context, callback ->
                manager.openGattServer(context, callback)?.also {
                    server = it
                    callback.onMtuChanged(device, 247)
                }
            }
        val acquired = requireNotNull(platform.open(profile, callbacks))
        assertFalse(acquired.start())
        assertEquals(listOf("failure:Io"), observed)
        assertEquals(emptyList<android.bluetooth.BluetoothGattService>(), server.services)
        assertEquals(1, BlePeripheralDevice.closes)
        acquired.close()
        assertEquals(1, BlePeripheralDevice.closes)
    }

    @Test
    fun cleanupFailureIsRememberedAcrossRepeatedCloseCalls() {
        open()
        BlePeripheralDevice.closeFails = true
        assertThrows(BlePeripheralCleanupException::class.java) { session.close() }
        assertThrows(BlePeripheralCleanupException::class.java) { session.close() }
        assertEquals(1, BlePeripheralDevice.closes)
    }
}
