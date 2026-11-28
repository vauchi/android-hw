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
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.vauchi.contract.BleAdvertisementObservation
import app.vauchi.contract.BleServiceUuid
import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** [eventsExecutor] must serialize event delivery with the caller's command execution. */
class AndroidBleScanPort internal constructor(
    context: Context,
    private val sink: BleEventSink,
    private val eventsExecutor: Executor,
    private val limits: BleScanLimits,
) : AutoCloseable {
    constructor(
        context: Context,
        onEvent: (Event) -> Unit,
        eventsExecutor: Executor = ContextCompat.getMainExecutor(context.applicationContext),
        retainedDeviceLimit: Int = 256,
    ) : this(
        context,
        BleEventSink { factory ->
            val observation = factory() ?: return@BleEventSink DeliveryError.Inactive
            onEvent(observation)
            null
        },
        eventsExecutor,
        BleScanLimits(retainedDevices = retainedDeviceLimit),
    )

    private class Epoch

    private class Failure(
        val epoch: Epoch,
        val event: Event,
    )

    private val application = context.applicationContext
    private val main = ContextCompat.getMainExecutor(application)
    private val admission = Any()
    private val closed = AtomicBoolean(false)
    private val epoch = AtomicReference(Epoch())
    private val current = AtomicReference<Scan?>()
    private val poisoned = AtomicBoolean(false)
    private val pendingFailure = AtomicReference<Failure?>()
    private var requestedService: String? = null
    private val devices = NativeBleDeviceCache(limits.retainedDevices)

    internal fun scannedDevice(deviceId: String): BluetoothDevice? = devices.find(deviceId)

    fun execute(command: Command): Boolean {
        val handled =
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
        flushFailure()
        return handled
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
        if (poisoned.get()) {
            reject(expected, Event.HardwareError(error = "ble_scan_cleanup_failed", transport = "BLE"))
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
            val acquired = Scan(scanner, expected, WeakReference(this))
            scan = acquired
            acquired.queue.set(callbackQueue(acquired))
            synchronized(admission) {
                if (closed.get() || epoch.get() !== expected) {
                    acquired.closed.set(true)
                    acquired.queue.getAndSet(null)?.close()
                    return
                }
                current.set(acquired)
                scanner.startScan(
                    listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuid)).build()),
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    acquired.callback,
                )
            }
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
            if (remembered) {
                post(
                    scan.epoch,
                    Event.BleAdvertisementObserved(BleAdvertisementObservation(id, rssi.toShort(), owned)),
                    scan,
                    id.toByteArray(Charsets.UTF_8).size + owned.size * 16,
                )
            }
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
        bytes: Int = 0,
    ) {
        if (closed.get()) return
        if (scan != null) {
            when (scan.queue.get()?.offer(bytes) { publish(expected, event, scan) }) {
                NativeCallbackAdmission.Overflow -> {
                    finish(scan, Event.HardwareError("ble_scan_callback_queue_full", "BLE"))
                }

                NativeCallbackAdmission.ExecutorUnavailable -> {
                    finish(
                        scan,
                        Event.HardwareError("ble_scan_callback_executor_unavailable", "BLE"),
                    )
                }

                else -> {
                    Unit
                }
            }
            return
        }
        val posted =
            Handler(Looper.getMainLooper()).post {
                try {
                    eventsExecutor.execute { publish(expected, event) }
                } catch (_: Exception) {
                    publish(expected, event)
                }
            }
        if (!posted) {
            pendingFailure.set(Failure(expected, event))
            flushFailure()
        }
    }

    private fun flushFailure() {
        if (Thread.holdsLock(admission)) return
        pendingFailure.getAndSet(null)?.let { publish(it.epoch, it.event) }
    }

    private fun publish(
        expected: Epoch,
        event: Event,
        scan: Scan? = null,
    ) {
        val result =
            try {
                sink.publish {
                    synchronized(admission) {
                        if (!closed.get() && epoch.get() === expected && (scan == null || active(scan))) event else null
                    }
                }
            } catch (_: Exception) {
                DeliveryError.Full
            }
        if (result != null && result != DeliveryError.Inactive) close()
    }

    private fun callbackQueue(scan: Scan): NativeCallbackQueue {
        val weak = scan.owner
        val executor = eventsExecutor
        val handler = Handler(Looper.getMainLooper())
        return NativeCallbackQueue(
            Executor { action ->
                if (!handler.post {
                        try {
                            executor.execute(action)
                        } catch (_: Exception) {
                            weak.get()?.finish(scan, Event.HardwareError("ble_scan_callback_executor_unavailable", "BLE"))
                        }
                    }
                ) {
                    throw RejectedExecutionException("ble_scan_callback_executor_unavailable")
                }
            },
            limits.callbackEvents,
            limits.callbackBytes,
        ) { reason ->
            weak.get()?.finish(
                scan,
                Event.HardwareError(
                    if (reason == NativeCallbackFailure.Capacity) "ble_scan_callback_queue_full" else "ble_scan_callback_failed",
                    "BLE",
                ),
            )
        }
    }

    @SuppressLint("MissingPermission") // Cleanup must still be attempted after permission was revoked.
    private fun release(scan: Scan?): Event? {
        if (scan == null || !scan.closed.compareAndSet(false, true)) return null
        scan.queue.getAndSet(null)?.close()
        return try {
            scan.scanner.stopScan(scan.callback)
            null
        } catch (_: SecurityException) {
            poisoned.set(true)
            Event.HardwareError(error = "ble_scan_cleanup_failed", transport = "BLE")
        } catch (_: Exception) {
            poisoned.set(true)
            Event.HardwareError(error = "ble_scan_cleanup_failed", transport = "BLE")
        }
    }

    override fun close() {
        val scan =
            synchronized(admission) {
                if (!closed.compareAndSet(false, true)) return
                devices.close()
                requestedService = null
                epoch.set(Epoch())
                current.getAndSet(null)
            }
        try {
            main.execute { release(scan) }
        } catch (_: Exception) {
            release(scan)
        }
    }

    private class Scan(
        val scanner: BluetoothLeScanner,
        val epoch: Epoch,
        val owner: WeakReference<AndroidBleScanPort>,
    ) {
        val closed = AtomicBoolean(false)
        val queue = AtomicReference<NativeCallbackQueue?>()
        val callback =
            object : ScanCallback() {
                override fun onScanResult(
                    callbackType: Int,
                    result: ScanResult,
                ) {
                    owner.get()?.observed(this@Scan, result)
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    owner.get()?.let { source -> results.forEach { source.observed(this@Scan, it) } }
                }

                override fun onScanFailed(errorCode: Int) {
                    owner.get()?.finish(this@Scan, Event.HardwareError(error = "ble_scan_failed_$errorCode", transport = "BLE"))
                }
            }
    }
}
