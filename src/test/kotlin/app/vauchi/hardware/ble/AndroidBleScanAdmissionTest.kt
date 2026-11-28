// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// Feature: contact_exchange.feature @exchange — bounded source admission under the hardware owner.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BleScannerDevice::class])
class AndroidBleScanAdmissionTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val main = shadowOf(Looper.getMainLooper())
    private val delivery = ArrayDeque<Runnable>()
    private val events = mutableListOf<Event>()
    private val resources = mutableListOf<AutoCloseable>()
    private lateinit var adapter: BluetoothAdapter
    private val radio get() = shadowOf(requireNotNull(adapter.bluetoothLeScanner))
    private val service = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
    private var accept = true

    @Before
    fun configureRadio() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        shadowOf(
            application,
        ).grantPermissions(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        BleScannerDevice.failAfterStart = false
        BleScannerDevice.stopFails = false
        BleScannerDevice.starts = 0
        BleScannerDevice.stops = 0
    }

    @After
    fun closeSources() {
        BleScannerDevice.stopFails = false
        resources.forEach(AutoCloseable::close)
        main.idle()
        radio.scanCallbacks.toList().forEach { adapter.bluetoothLeScanner.stopScan(it) }
    }

    private fun owner(
        limits: BleScanLimits = BleScanLimits(),
        executor: Executor = Executor(delivery::addLast),
    ) = AndroidHardwareExecutor(
        application,
        CameraPort { _, _ -> error("camera not requested") },
        executor,
        bleScanLimits = limits,
    ) { event ->
        if (accept) events.add(event)
        accept
    }.also(resources::add)

    private fun start(owner: AndroidHardwareExecutor) {
        assertTrue(owner.execute(Command.BleStartScanning(service)))
        main.idle()
    }

    private fun emit(callback: ScanCallback = radio.scanCallbacks.single()) {
        val record =
            ReflectionHelpers.callStaticMethod<ScanRecord>(
                ScanRecord::class.java,
                "parseFromBytes",
                ClassParameter.from(ByteArray::class.java, byteArrayOf(3, 3, 0xaa.toByte(), 0xfe.toByte(), 0)),
            )
        callback.onScanResult(1, ScanResult(adapter.getRemoteDevice("12:34:56:78:9A:BC"), record, -47, 1000))
    }

    private fun drain() {
        main.idle()
        while (delivery.isNotEmpty()) {
            delivery.removeFirst().run()
            main.idle()
        }
    }

    private fun duringBluetoothLookup(action: () -> Unit): Context =
        object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this

            override fun getSystemService(name: String): Any? {
                if (name == Context.BLUETOOTH_SERVICE) action()
                return super.getSystemService(name)
            }
        }

    @Test
    fun closingDuringNativeLookupCannotInstallOrStartALateSource() {
        lateinit var port: AndroidBleScanPort
        val context = duringBluetoothLookup { port.close() }
        port = AndroidBleScanPort(context, events::add, Executor(delivery::addLast))
        resources.add(port)
        assertTrue(port.execute(Command.BleStartScanning(service)))
        drain()
        assertEquals(0, BleScannerDevice.starts)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertFalse(port.execute(Command.BleStartScanning(service)))
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun replacementDuringNativeLookupStartsOnlyTheCurrentSource() {
        lateinit var port: AndroidBleScanPort
        var replace = true
        val context =
            duringBluetoothLookup {
                if (replace) {
                    replace = false
                    assertTrue(port.execute(Command.BleStartScanning("b1b2c3d4-e5f6-7890-abcd-ef1234567890")))
                }
            }
        port = AndroidBleScanPort(context, events::add, Executor(delivery::addLast))
        resources.add(port)
        assertTrue(port.execute(Command.BleStartScanning(service)))
        drain()
        assertEquals(1, BleScannerDevice.starts)
        assertEquals(1, radio.scanCallbacks.size)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun sourceFloodKeepsBoundedPendingWorkAndPublishesOneTerminalCapacityOutcome() {
        val owner = owner(BleScanLimits(callbackEvents = 2))
        start(owner)
        val callback = radio.scanCallbacks.single()
        repeat(100) { emit(callback) }
        main.idle()
        assertTrue(delivery.size <= 2)
        drain()
        assertEquals(listOf(Event.HardwareError("ble_scan_callback_queue_full", "BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun ownedAdvertisementBytesHaveAnIndependentQueueBudget() {
        val owner = owner(BleScanLimits(callbackEvents = 10, callbackBytes = 1))
        start(owner)
        emit()
        drain()
        assertEquals(listOf(Event.HardwareError("ble_scan_callback_queue_full", "BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun ownerCloseFencesAnObservationAlreadyQueuedForAdmission() {
        val owner = owner()
        start(owner)
        emit()
        owner.close()
        drain()
        assertEquals(emptyList<Event>(), events)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertFalse(owner.execute(Command.BleStartScanning(service)))
    }

    @Test
    fun refusedAdmissionImmediatelyFencesAndReleasesTheHardwareOwner() {
        val owner = owner()
        start(owner)
        accept = false
        emit()
        drain()
        assertEquals(emptyList<Event>(), events)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertFalse(owner.execute(Command.BleStartScanning(service)))
    }

    @Test
    fun unavailableCallbackExecutorReportsFixedFailureAndReleasesTheSource() {
        val owner = owner(executor = Executor { throw RejectedExecutionException("private executor state") })
        start(owner)
        emit()
        drain()
        assertEquals(listOf(Event.HardwareError("ble_scan_callback_executor_unavailable", "BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun factoryRechecksCancellationAtTheMomentTheHostAdmitsAnObservation() {
        lateinit var port: AndroidBleScanPort
        var cancel = true
        port =
            AndroidBleScanPort(
                application,
                BleEventSink { factory ->
                    if (cancel) {
                        cancel = false
                        assertTrue(port.execute(Command.BleStopScanning))
                    }
                    val observation = factory() ?: return@BleEventSink DeliveryError.Inactive
                    events.add(observation)
                    null
                },
                Executor(delivery::addLast),
                BleScanLimits(),
            )
        resources.add(port)
        assertTrue(port.execute(Command.BleStartScanning(service)))
        main.idle()
        emit()
        drain()
        assertEquals(emptyList<Event>(), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun sourceLockIsReleasedBeforeEnteringTheHostSink() {
        lateinit var port: AndroidBleScanPort
        port =
            AndroidBleScanPort(
                application,
                BleEventSink { factory ->
                    val worker = Thread { assertTrue(port.execute(Command.BleStopScanning)) }
                    worker.start()
                    worker.join(5000)
                    assertFalse("source lock must not be held during host admission", worker.isAlive)
                    assertNull(factory())
                    DeliveryError.Inactive
                },
                Executor(delivery::addLast),
                BleScanLimits(),
            )
        resources.add(port)
        assertTrue(port.execute(Command.BleStartScanning(service)))
        main.idle()
        emit()
        drain()
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun failedNativeCleanupPreventsAnotherAcquisitionOnTheSamePort() {
        val owner = owner()
        start(owner)
        BleScannerDevice.stopFails = true
        assertTrue(owner.execute(Command.BleStopScanning))
        drain()
        assertEquals(1, BleScannerDevice.starts)
        assertEquals(Event.HardwareError("ble_scan_cleanup_failed", "BLE"), events.last())
        BleScannerDevice.stopFails = false
        assertTrue(owner.execute(Command.BleStartScanning(service)))
        drain()
        assertEquals(1, BleScannerDevice.starts)
        assertEquals(Event.HardwareError("ble_scan_cleanup_failed", "BLE"), events.last())
    }
}
