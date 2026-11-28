// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.vauchi.contract.BleAdvertisementObservation
import app.vauchi.contract.BleServiceUuid
import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.Event
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** [eventsExecutor] must serialize event delivery with the caller's command execution. */
class AndroidBleScanPort(
    context: Context,
    private val onEvent: (Event) -> Unit,
    private val eventsExecutor: Executor = ContextCompat.getMainExecutor(context.applicationContext),
    retainedDeviceLimit: Int = 256,
) : AutoCloseable {
    private class Epoch

    private val application = context.applicationContext
    private val main = ContextCompat.getMainExecutor(application)
    private val admission = Any()
    private val closed = AtomicBoolean(false)
    private val epoch = AtomicReference(Epoch())
    private val current = AtomicReference<Scan?>()
    private var requestedService: String? = null
    private val devices = NativeBleDeviceCache(retainedDeviceLimit)

    internal fun scannedDevice(deviceId: String): BluetoothDevice? = devices.find(deviceId)

    fun execute(command: Command): Boolean =
        synchronized(admission) {
            if (closed.get()) return false
            when (command) {
                is Command.BleStartScanning -> {
                    if (requestedService == command.serviceUuid) return true
                    devices.clear()
                    requestedService = command.serviceUuid
                    val expected = Epoch().also(epoch::set)
                    main.execute { if (!closed.get() && epoch.get() === expected) start(command.serviceUuid, expected) }
                }

                Command.BleStopScanning -> {
                    requestedService = null
                    val expected = Epoch().also(epoch::set)
                    main.execute { release(current.getAndSet(null))?.let { post(expected, it) } }
                }

                else -> {
                    return false
                }
            }
            true
        }

    private fun hasPermission(): Boolean {
        val required =
            if (Build.VERSION.SDK_INT >= 31) {
                listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        return required.all { ContextCompat.checkSelfPermission(application, it) == PackageManager.PERMISSION_GRANTED }
    }

    @SuppressLint("MissingPermission") // Checked before acquisition and again before reporting native observations.
    private fun start(service: String, expected: Epoch) {
        val cleanup = release(current.getAndSet(null))
        if (cleanup != null) {
            reject(expected, cleanup)
            return
        }
        if (!application.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            reject(expected, Event.HardwareUnavailable("BLE"))
            return
        }
        if (!hasPermission()) {
            reject(expected, Event.PermissionDenied("BLE"))
            return
        }
        val uuid =
            try {
                UUID.fromString(service)
            } catch (_: IllegalArgumentException) {
                reject(expected, Event.HardwareError(error = "ble_scan_invalid_request", transport = "BLE"))
                return
            }
        var scan: Scan? = null
        try {
            val adapter = (application.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            if (scanner == null) {
                reject(expected, Event.HardwareUnavailable("BLE"))
                return
            }
            scan = Scan(scanner, expected)
            current.set(scan)
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scan.callback,
            )
        } catch (_: SecurityException) {
            if (scan == null) reject(expected, Event.PermissionDenied("BLE")) else finish(scan, Event.PermissionDenied("BLE"))
        } catch (_: Exception) {
            val failure = Event.HardwareError(error = "ble_scan_start_failed", transport = "BLE")
            if (scan == null) reject(expected, failure) else finish(scan, failure)
        }
    }

    private fun active(scan: Scan): Boolean = !closed.get() && !scan.closed.get() && current.get() === scan && epoch.get() === scan.epoch

    @SuppressLint("MissingPermission") // A revocation terminates the source before any native identifier is read.
    private fun observed(scan: Scan, result: ScanResult) {
        if (!active(scan)) return
        if (!hasPermission()) {
            finish(scan, Event.PermissionDenied("BLE"))
            return
        }
        try {
            val device = result.device
            val id = device.address
            val rssi = result.rssi
            val uuids = result.scanRecord?.serviceUuids.orEmpty()
            if (id.length !in 1..128 || id.any { it.isISOControl() } || id.toByteArray(Charsets.UTF_8).size > 128 ||
                rssi !in Short.MIN_VALUE..Short.MAX_VALUE || uuids.size > 32
            ) {
                return
            }
            // ScanRecord expands native UUID widths; report that loss rather than guessing a wire width.
            val owned =
                uuids.map { value ->
                    val uuid = value.uuid
                    val bytes =
                        ByteBuffer
                            .allocate(16)
                            .putLong(uuid.mostSignificantBits)
                            .putLong(uuid.leastSignificantBits)
                            .array()
                    BleServiceUuid.Normalized(ContractBytes.copyOf(bytes))
                }
            val remembered = synchronized(admission) { active(scan) && devices.remember(id, device) }
            if (remembered) post(scan.epoch, Event.BleAdvertisementObserved(BleAdvertisementObservation(id, rssi.toShort(), owned)), scan)
        } catch (_: SecurityException) {
            finish(scan, Event.PermissionDenied("BLE"))
        } catch (_: Exception) {
            finish(scan, Event.HardwareError(error = "ble_scan_read_failed", transport = "BLE"))
        }
    }

    private fun finish(
        scan: Scan,
        failure: Event,
    ) {
        if (!active(scan) || !current.compareAndSet(scan, null)) return
        val event = release(scan) ?: failure
        reject(scan.epoch, event)
    }

    private fun reject(
        expected: Epoch,
        event: Event,
    ) {
        synchronized(admission) { if (epoch.get() === expected) requestedService = null }
        post(expected, event)
    }

    private fun post(
        expected: Epoch,
        event: Event,
        scan: Scan? = null,
    ) {
        if (closed.get()) return
        eventsExecutor.execute {
            synchronized(admission) {
                if (!closed.get() && epoch.get() === expected && (scan == null || active(scan))) onEvent(event)
            }
        }
    }

    @SuppressLint("MissingPermission") // Cleanup must still be attempted after permission was revoked.
    private fun release(scan: Scan?): Event? {
        if (scan == null || !scan.closed.compareAndSet(false, true)) return null
        return try {
            scan.scanner.stopScan(scan.callback)
            null
        } catch (_: SecurityException) {
            Event.PermissionDenied("BLE")
        } catch (_: Exception) {
            Event.HardwareError(error = "ble_scan_cleanup_failed", transport = "BLE")
        }
    }

    override fun close() {
        synchronized(admission) {
            if (!closed.compareAndSet(false, true)) return
            devices.close()
            requestedService = null
            epoch.set(Epoch())
            main.execute { release(current.getAndSet(null)) }
        }
    }

    private inner class Scan(
        val scanner: BluetoothLeScanner,
        val epoch: Epoch,
    ) {
        val closed = AtomicBoolean(false)
        val callback =
            object : ScanCallback() {
                override fun onScanResult(
                    callbackType: Int,
                    result: ScanResult,
                ) {
                    observed(this@Scan, result)
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach { observed(this@Scan, it) }
                }

                override fun onScanFailed(errorCode: Int) {
                    finish(this@Scan, Event.HardwareError(error = "ble_scan_failed_$errorCode", transport = "BLE"))
                }
            }
    }
}
