// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowBluetoothGatt
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// Feature: contact_exchange.feature @exchange — native central GATT ownership and callbacks.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BleCentralGatt::class])
@Suppress("DEPRECATION") // Exercise both callback/value APIs across the supported Android versions.
class AndroidBleCentralPlatformTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val profile = NativeBleCentralProfile.from(PreparedBleFixtures.central())
    private val tasks = ArrayDeque<Runnable>()
    private val observations = mutableListOf<String>()
    private val values = mutableListOf<ByteArray?>()
    private lateinit var adapter: BluetoothAdapter
    private lateinit var gatt: BluetoothGatt
    private lateinit var callback: BluetoothGattCallback
    private lateinit var session: BleCentralSession
    private val id = "12:34:56:78:9A:BC"
    private val device get() = adapter.getRemoteDevice(id)
    private var acquiredDevice: BluetoothDevice? = null
    private var acquisitions = 0
    private var onConnect: (() -> Unit)? = null
    private var executor = Executor(tasks::addLast)
    private val service = BluetoothGattService(profile.service, 0)
    private val characteristic = BluetoothGattCharacteristic(profile.requiredCharacteristics.single(), 2 or 8 or 16, 0)
    private val descriptor = BluetoothGattDescriptor(profile.subscriptions.single().descriptor, 0)
    private val callbacks =
        object : BleCentralCallbacks {
            override fun connectionChanged(
                connected: Boolean,
                status: Int,
            ) {
                observations.add("connected:$connected:$status")
            }

            override fun mtuChanged(
                mtu: Int,
                success: Boolean,
            ) {
                observations.add("mtu:$mtu:$success")
            }

            override fun servicesDiscovered(success: Boolean) {
                observations.add("services:$success")
            }

            override fun written(
                characteristic: UUID,
                success: Boolean,
            ) {
                observations.add("write:$success")
            }

            override fun read(
                characteristic: UUID,
                success: Boolean,
                value: ByteArray?,
            ) {
                observations.add("read:$success")
                values.add(value)
            }

            override fun descriptorWritten(
                characteristic: UUID,
                descriptor: UUID,
                success: Boolean,
            ) {
                observations.add("descriptor:$success")
            }

            override fun notified(
                characteristic: UUID,
                value: ByteArray,
            ) {
                observations.add("notification")
                values.add(value)
            }

            override fun failure(reason: BleCentralFailure) {
                observations.add("failure:$reason")
            }
        }

    @Before fun configureRadio() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        characteristic.addDescriptor(descriptor)
        service.addCharacteristic(characteristic)
        BleCentralGatt.reset()
    }

    private fun platform(
        limits: BleCentralLimits = BleCentralLimits(),
        cached: BluetoothDevice? = device,
    ) = AndroidBleCentralPlatform(ContextWrapper(application), limits, { cached }, executor) { selected, context, cb ->
        acquisitions++
        acquiredDevice = selected
        assertSame(application, context)
        callback = cb
        gatt = ShadowBluetoothGatt.newInstance(selected)
        shadowOf(gatt).setGattCallback(cb)
        shadowOf(gatt).addDiscoverableService(service)
        onConnect?.invoke()
        gatt
    }

    private fun open(limits: BleCentralLimits = BleCentralLimits()) {
        session = requireNotNull(platform(limits).open(id, profile, callbacks))
        assertTrue(session.start())
    }

    private fun discover() {
        assertEquals(BleGattAdmission.Accepted, session.perform(BleGattOperation.Discover))
    }

    private fun drain() {
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    private fun changed(value: ByteArray) {
        if (Build.VERSION.SDK_INT >= 33) {
            callback.onCharacteristicChanged(gatt, characteristic, value)
        } else {
            characteristic.value = value
            callback.onCharacteristicChanged(gatt, characteristic)
        }
    }

    @Test fun acquisitionIsDeferredUntilStartAndPreservesTheScannedDeviceObject() {
        val selected = device
        session = requireNotNull(platform(cached = selected).open(id, profile, callbacks))
        assertEquals(0, acquisitions)
        assertTrue(session.start())
        assertFalse(session.start())
        assertEquals(1, acquisitions)
        assertSame(selected, acquiredDevice)
        callback.onConnectionStateChange(gatt, 0, 2)
        assertEquals(0, observations.size)
        drain()
        assertEquals(listOf("connected:true:0"), observations)
        session.close()
        session.close()
        assertEquals(1, BleCentralGatt.closes)
        assertEquals(1, BleCentralGatt.disconnects)
    }

    @Test fun nativeMtuDiscoveryAndPreparedDescriptorsUseTheSuppliedValues() {
        open()
        assertTrue(session.requestMtu(247))
        assertFalse(session.isComplete())
        discover()
        assertTrue(session.isComplete())
        val sub = profile.subscriptions.single()
        assertEquals(
            BleGattAdmission.Accepted,
            session.perform(BleGattOperation.Subscribe(sub.characteristic, sub.descriptor, sub.value())),
        )
        assertEquals(listOf(247), BleCentralGatt.mtuRequests)
        assertArrayEquals(byteArrayOf(1, 0), BleCentralGatt.descriptors.single())
        assertEquals(1, BleCentralGatt.discoveries)
        session.close()
    }

    @Test fun writesUseTheRequestedModeAndReportBusyOrMissingNativeAttributes() {
        open()
        discover()
        val value = byteArrayOf(7, 8)
        assertEquals(BleGattAdmission.Accepted, session.perform(BleGattOperation.Write(characteristic.uuid, value, 2)))
        value.fill(99)
        assertEquals(2, BleCentralGatt.writes.single().first)
        assertArrayEquals(byteArrayOf(7, 8), BleCentralGatt.writes.single().second)
        BleCentralGatt.accepted = false
        assertEquals(BleGattAdmission.Busy, session.perform(BleGattOperation.Read(characteristic.uuid)))
        assertEquals(BleGattAdmission.MissingAttribute, session.perform(BleGattOperation.Read(UUID.randomUUID())))
        session.close()
    }

    @Test fun callbacksSnapshotValuesBeforeQueueingAndIgnoreAnotherGatt() {
        open()
        discover()
        val bytes = byteArrayOf(3, 4)
        changed(bytes)
        if (Build.VERSION.SDK_INT >= 33) {
            callback.onCharacteristicRead(gatt, characteristic, bytes, 0)
        } else {
            characteristic.value = bytes
            callback.onCharacteristicRead(gatt, characteristic, 0)
        }
        bytes.fill(99)
        characteristic.value = byteArrayOf(88)
        callback.onConnectionStateChange(ShadowBluetoothGatt.newInstance(device), 0, 2)
        drain()
        assertEquals(listOf("services:true", "notification", "read:true"), observations)
        assertEquals(2, values.size)
        values.forEach { assertArrayEquals(byteArrayOf(3, 4), it) }
        session.close()
        changed(byteArrayOf(2))
        drain()
        assertEquals(3, observations.size)
    }

    @Test fun boundedCallbacksTerminateOnceWithoutDeliveringDiscardedObservations() {
        open(BleCentralLimits(callbackEvents = 1))
        callback.onConnectionStateChange(gatt, 0, 2)
        callback.onMtuChanged(gatt, 247, 0)
        drain()
        assertEquals(listOf("failure:Capacity"), observations)
        assertEquals(1, BleCentralGatt.closes)
        assertEquals(1, BleCentralGatt.disconnects)
        session.close()
    }

    @Test fun executorRefusalTerminatesAndReportsAFixedOutcome() {
        executor = Executor { throw RejectedExecutionException("private state") }
        open()
        callback.onConnectionStateChange(gatt, 0, 2)
        assertEquals(listOf("failure:Io"), observations)
        assertEquals(1, BleCentralGatt.closes)
    }

    @Test fun missingRadioOrPermissionDoesNotAcquireAndRevocationClosesExistingIo() {
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        assertNull(platform().open(id, profile, callbacks))
        assertEquals(0, acquisitions)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        if (Build.VERSION.SDK_INT >= 31) {
            shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            assertThrows(SecurityException::class.java) { platform().open(id, profile, callbacks) }
            shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            open()
            shadowOf(application).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            assertFalse(session.requestMtu(247))
            assertEquals(listOf("failure:Denied"), observations)
            assertEquals(1, BleCentralGatt.closes)
        }
    }

    @Test fun gattReturnedAfterCancellationIsClosedAndItsFailedCleanupRemainsObservable() {
        session = requireNotNull(platform().open(id, profile, callbacks))
        onConnect = {
            session.close()
            BleCentralGatt.closeFails = true
        }
        assertThrows(BleCentralCleanupException::class.java) { session.start() }
        assertThrows(BleCentralCleanupException::class.java) { session.close() }
        assertEquals(1, BleCentralGatt.closes)
        assertEquals(1, BleCentralGatt.disconnects)
        callback.onConnectionStateChange(gatt, 0, 2)
        drain()
        assertEquals(0, observations.size)
    }
}
