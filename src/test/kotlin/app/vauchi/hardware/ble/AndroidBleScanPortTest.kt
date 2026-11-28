// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.os.ParcelUuid
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.BleAdvertisementObservation
import app.vauchi.contract.BleServiceUuid
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowBluetoothLeScanner
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [BleScannerDevice::class])
class AndroidBleScanPortTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val main = shadowOf(Looper.getMainLooper())
    private val delivery = ArrayDeque<Runnable>()
    private val events = mutableListOf<Event>()
    private val port = AndroidBleScanPort(application, events::add, Executor(delivery::addLast))
    private lateinit var adapter: BluetoothAdapter
    private lateinit var scanner: BluetoothLeScanner
    private lateinit var radio: ShadowBluetoothLeScanner
    private val service = "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
    private val otherService = "b1b2c3d4-e5f6-7890-abcd-ef1234567890"
    private val address = "12:34:56:78:9A:BC"

    @Test
    fun nativeScannedDeviceSurvivesScanStopUntilTheNextScanOrOwnerClose() {
        start()
        val scanned = result()
        radio.scanCallbacks.single().onScanResult(1, scanned)
        assertSame(scanned.device, port.scannedDevice(address.lowercase()))
        assertTrue(port.execute(Command.BleStopScanning))
        main.idle()
        assertSame(scanned.device, port.scannedDevice(address))
        assertTrue(port.execute(Command.BleStartScanning(otherService)))
        assertNull(port.scannedDevice(address))
        main.idle()
        radio.scanCallbacks.single().onScanResult(1, scanned)
        assertSame(scanned.device, port.scannedDevice(address))
        port.close()
        assertNull(port.scannedDevice(address))
    }

    @Test
    fun aRetiredScanCannotRepopulateTheNativeDeviceCache() {
        start()
        val retired = radio.scanCallbacks.single()
        assertTrue(port.execute(Command.BleStartScanning(otherService)))
        retired.onScanResult(1, result())
        assertNull(port.scannedDevice(address))
        main.idle()
        retired.onScanResult(1, result())
        assertNull(port.scannedDevice(address))
    }

    @Test
    fun replacementDuringCallbackCopyCannotRetainTheRetiredNativeHandle() {
        start()
        val copying = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val record = record()
        val paused =
            object : AbstractList<ParcelUuid>() {
                override val size = 1

                override fun get(index: Int): ParcelUuid {
                    copying.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    return ParcelUuid(UUID.fromString(service))
                }
            }
        ReflectionHelpers.setField(record, "mServiceUuids", paused)
        val retired = radio.scanCallbacks.single()
        val worker = Thread { retired.onScanResult(1, result(record = record)) }
        worker.start()
        try {
            assertTrue(copying.await(5, TimeUnit.SECONDS))
            assertTrue(port.execute(Command.BleStartScanning(otherService)))
            resume.countDown()
            worker.join(5000)
            assertFalse(worker.isAlive)
            assertNull(port.scannedDevice(address))
        } finally {
            resume.countDown()
            worker.join(5000)
        }
    }

    @Before
    fun configureRadio() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH, true)
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        ShadowBluetoothAdapter.setIsBluetoothSupported(true)
        adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        shadowOf(adapter).setState(BluetoothAdapter.STATE_ON)
        scanner = requireNotNull(adapter.bluetoothLeScanner)
        radio = shadowOf(scanner)
        shadowOf(application).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
        )
        grantPermissions()
        BleScannerDevice.starts = 0
        BleScannerDevice.failAfterStart = false
    }

    private fun grantPermissions() {
        if (Build.VERSION.SDK_INT >=
            31
        ) {
            shadowOf(application).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            shadowOf(application).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun start(uuid: String = service) {
        assertTrue(port.execute(Command.BleStartScanning(uuid)))
        main.idle()
    }

    private fun deliver() {
        main.idle()
        while (delivery.isNotEmpty()) {
            delivery.removeFirst().run()
            main.idle()
        }
    }

    private fun record(count: Int = 1): ScanRecord {
        val bytes = mutableListOf((1 + count * 2).toByte(), 3.toByte())
        repeat(count) {
            bytes.add((0xaa + it).toByte())
            bytes.add(0xfe.toByte())
        }
        bytes.add(17)
        bytes.add(7)
        bytes.addAll(listOf(0xff, 0xee, 0xdd, 0xcc, 0xbb, 0xaa, 0x99, 0x88, 0x77, 0x66, 0x55, 0x44, 0x33, 0x22, 0x11, 0).map(Int::toByte))
        bytes.add(0)
        return ReflectionHelpers.callStaticMethod(
            ScanRecord::class.java,
            "parseFromBytes",
            ClassParameter.from(ByteArray::class.java, bytes.toByteArray()),
        )
    }

    private fun result(
        rssi: Int = -47,
        record: ScanRecord? = record(),
    ): ScanResult = ScanResult(adapter.getRemoteDevice(address), record, rssi, 1000)

    private fun expected(rssi: Short = -47): Event =
        Event.BleAdvertisementObserved(
            BleAdvertisementObservation(
                address,
                rssi,
                listOf(
                    BleServiceUuid.Normalized(
                        listOf(0, 0, 0xfe, 0xaa, 0, 0, 0x10, 0, 0x80, 0, 0, 0x80, 0x5f, 0x9b, 0x34, 0xfb).map(Int::toUByte),
                    ),
                    BleServiceUuid.Normalized(
                        listOf(
                            0,
                            0x11,
                            0x22,
                            0x33,
                            0x44,
                            0x55,
                            0x66,
                            0x77,
                            0x88,
                            0x99,
                            0xaa,
                            0xbb,
                            0xcc,
                            0xdd,
                            0xee,
                            0xff,
                        ).map(Int::toUByte),
                    ),
                ),
            ),
        )

    @After
    fun releaseRadio() {
        BleScannerDevice.failAfterStart = false
        grantPermissions()
        port.close()
        main.idle()
        radio.scanCallbacks.toList().forEach(scanner::stopScan)
        delivery.clear()
    }

    @Test
    fun preparedFiltersAndAllNativeUuidValuesReachTheContractWithoutTokenDecoding() {
        start()
        val scan = radio.activeScans.single()
        assertEquals(
            UUID.fromString(service),
            scan
                .scanFilters()
                .single()
                .serviceUuid
                ?.uuid,
        )
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, requireNotNull(scan.scanSettings()).scanMode)
        requireNotNull(scan.scanCallback()).onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, result())
        assertTrue(events.isEmpty())
        deliver()
        assertEquals(listOf(expected()), events)
    }

    @Test
    fun missingPermissionReportsDenialWithoutAcquiringAScannerOrOpeningUi() {
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_SCAN)
        start()
        deliver()
        assertEquals(listOf(Event.PermissionDenied("BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertEquals(0, BleScannerDevice.starts)
    }

    @Test
    fun missingOrDisabledRadioReportsUnavailable() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, false)
        start()
        deliver()
        assertEquals(listOf(Event.HardwareUnavailable("BLE")), events)
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(adapter).setState(BluetoothAdapter.STATE_OFF)
        events.clear()
        start()
        deliver()
        assertEquals(listOf(Event.HardwareUnavailable("BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun anIdenticalStartIsIdempotentAndStopDropsQueuedAndLateObservations() {
        start()
        val callback = radio.scanCallbacks.single()
        start()
        assertEquals(1, BleScannerDevice.starts)
        callback.onScanResult(1, result())
        assertTrue(port.execute(Command.BleStopScanning))
        callback.onScanResult(1, result())
        deliver()
        main.idle()
        callback.onScanResult(1, result())
        deliver()
        assertTrue(events.isEmpty())
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun cancellingAQueuedStartNeverAcquiresTheRadio() {
        assertTrue(port.execute(Command.BleStartScanning(service)))
        assertTrue(port.execute(Command.BleStopScanning))
        main.idle()
        deliver()
        assertEquals(0, BleScannerDevice.starts)
        assertTrue(events.isEmpty())
    }

    @Test
    fun replacementRejectsEveryOldCallbackBeforeItsQueuedCleanup() {
        start()
        val old = radio.scanCallbacks.single()
        old.onScanResult(1, result())
        port.execute(Command.BleStartScanning(otherService))
        old.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        deliver()
        assertTrue(events.isEmpty())
        main.idle()
        val fresh = radio.scanCallbacks.single()
        assertNotSame(old, fresh)
        assertEquals(
            UUID.fromString(otherService),
            radio.activeScans
                .single()
                .scanFilters()
                .single()
                .serviceUuid
                ?.uuid,
        )
        old.onScanResult(1, result())
        fresh.onScanResult(1, result())
        deliver()
        assertEquals(listOf(expected()), events)
    }

    @Test
    fun nativeFailureReleasesOwnershipAndOnlyANewCommandRetries() {
        start()
        radio.scanCallbacks.single().onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        main.idle()
        deliver()
        assertEquals(listOf(Event.HardwareError(error = "ble_scan_failed_3", transport = "BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertEquals(1, BleScannerDevice.starts)
        start()
        assertEquals(2, BleScannerDevice.starts)
        assertEquals(1, radio.scanCallbacks.size)
    }

    @Test
    fun revokedPermissionStopsTheNativeSourceBeforeReportingDenial() {
        start()
        val callback = radio.scanCallbacks.single()
        shadowOf(application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_SCAN)
        callback.onScanResult(1, result())
        main.idle()
        deliver()
        assertEquals(listOf(Event.PermissionDenied("BLE")), events)
        assertTrue(radio.scanCallbacks.isEmpty())
    }

    @Test
    fun invalidPreparedServiceIdentifiersFailWithoutNativeWork() {
        start("not-a-uuid")
        deliver()
        assertEquals(listOf(Event.HardwareError(error = "ble_scan_invalid_request", transport = "BLE")), events)
        assertEquals(0, BleScannerDevice.starts)
    }

    @Test
    fun partialNativeAcquisitionIsReleasedAndItsDescriptionIsNotExposed() {
        BleScannerDevice.failAfterStart = true
        start()
        main.idle()
        deliver()
        assertEquals(1, BleScannerDevice.starts)
        assertTrue(radio.scanCallbacks.isEmpty())
        assertEquals(listOf(Event.PermissionDenied("BLE")), events)
    }

    @Test
    fun malformedObservationsDoNotGrowTheContractOrTerminateAValidScan() {
        start()
        val callback = radio.scanCallbacks.single()
        callback.onScanResult(1, result(record = record(33)))
        callback.onScanResult(1, result(rssi = 40000))
        callback.onScanResult(1, result())
        deliver()
        assertEquals(listOf(expected()), events)
        assertEquals(1, radio.scanCallbacks.size)
    }

    @Test
    fun duplicateAndBatchedNativeReportsAreForwardedWithoutFrontendPeerPolicy() {
        start()
        radio.scanCallbacks.single().onBatchScanResults(mutableListOf(result(), result(), result(record = null)))
        deliver()
        assertEquals(
            listOf(expected(), expected(), Event.BleAdvertisementObserved(BleAdvertisementObservation(address, -47, emptyList()))),
            events,
        )
        port.close()
        main.idle()
        assertTrue(radio.scanCallbacks.isEmpty())
        assertFalse(port.execute(Command.BleStartScanning(service)))
        assertFalse(port.execute(Command.LocationRequest(1000u)))
    }

    @Test
    fun onlyTheRequestedScanCanDeliverAcrossRandomNativeAndDeliveryQueues() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.int(0..5), 1..60)) { generated ->
                val queued = ArrayDeque<Runnable>()
                val observed = mutableListOf<Event>()
                val accepted = mutableListOf<Event>()
                val pending = mutableListOf<Pair<Int, Event>>()
                val callbacks = mutableMapOf<ScanCallback, Int>()
                var requested: String? = null
                var generation = 0
                val runtime = AndroidBleScanPort(application, observed::add, Executor(queued::addLast))

                fun drain() {
                    main.idle()
                    pending.filter { requested != null && it.first == generation }.forEach { accepted.add(it.second) }
                    pending.clear()
                    while (queued.isNotEmpty()) queued.removeFirst().run()
                    assertEquals(accepted, observed)
                }

                fun idleNative() {
                    main.idle()
                    assertEquals(if (requested == null) 0 else 1, radio.scanCallbacks.size)
                    radio.scanCallbacks.forEach { callbacks.putIfAbsent(it, generation) }
                }

                try {
                    for (action in listOf(0, 3, 4, 2, 5) + generated) {
                        when (action) {
                            0, 1 -> {
                                val next = if (action == 0) service else otherService
                                if (requested != next) generation++
                                requested = next
                                assertTrue(runtime.execute(Command.BleStartScanning(next)))
                            }

                            2 -> {
                                requested = null
                                generation++
                                assertTrue(runtime.execute(Command.BleStopScanning))
                            }

                            3 -> {
                                idleNative()
                            }

                            4 -> {
                                callbacks.forEach { (callback, owner) ->
                                    val rssi = (-40 - owner).toShort()
                                    callback.onScanResult(1, result(rssi.toInt()))
                                    if (requested != null && owner == generation) pending.add(owner to expected(rssi))
                                }
                            }

                            5 -> {
                                drain()
                            }
                        }
                    }
                    drain()
                    idleNative()
                    requested = null
                    generation++
                    runtime.close()
                    drain()
                    idleNative()
                    assertFalse(runtime.execute(Command.BleStartScanning(service)))
                } finally {
                    runtime.close()
                    main.idle()
                    radio.scanCallbacks.toList().forEach(scanner::stopScan)
                }
            }
        }
}
