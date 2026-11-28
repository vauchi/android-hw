// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.Executor

@SuppressLint("MissingPermission") // Native entry points and callbacks recheck CONNECT under the owned handle lock.
internal class AndroidGattCentralSession(
    private val application: Context,
    private val device: BluetoothDevice,
    private val profile: NativeBleCentralProfile,
    private val callbacks: BleCentralCallbacks,
    limits: BleCentralLimits,
    executor: Executor,
    private val connect: (BluetoothDevice, Context, BluetoothGattCallback) -> BluetoothGatt?,
) : BleCentralSession {
    private val guard = Any()
    private var gatt: BluetoothGatt? = null
    private var started = false
    private var closed = false
    private var fenced = false
    private var cleanupFailed = false
    private var failureDelivered = false
    private var pendingFailure: BleCentralFailure? = null
    private val queue =
        NativeCallbackQueue(executor, limits.callbackEvents, limits.callbackBytes) {
            fail(if (it == NativeCallbackFailure.Capacity) BleCentralFailure.Capacity else BleCentralFailure.Io)
        }

    override fun start(): Boolean =
        native(false) {
            if (started) return@native false
            started = true
            val acquired = connect(device, application, nativeCallback) ?: return@native false
            if (closed || fenced) {
                closeGatt(acquired)
                if (cleanupFailed) throw BleCentralCleanupException()
                false
            } else {
                gatt = acquired
                true
            }
        }

    override fun requestMtu(mtu: Int): Boolean =
        native(false) {
            require(mtu in 23..517) { "ble_invalid_mtu" }
            gatt?.requestMtu(mtu) ?: false
        }

    override fun isComplete(): Boolean =
        native(false) {
            val service = gatt?.getService(profile.service) ?: return@native false
            profile.requiredCharacteristics.all { service.getCharacteristic(it) != null } &&
                profile.subscriptions.all {
                    val characteristic = service.getCharacteristic(it.characteristic)
                    characteristic != null && characteristic.getDescriptor(it.descriptor) != null &&
                        characteristic.properties and
                        (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) !=
                        0
                } &&
                profile.writeModes.all { (uuid, mode) ->
                    service.getCharacteristic(uuid)?.let { writable(it, mode) } == true
                }
        }

    @Suppress("DEPRECATION") // Android 26–32 require mutable attribute values before the native write call.
    override fun perform(operation: BleGattOperation): BleGattAdmission =
        native(BleGattAdmission.Busy) {
            val owned = gatt ?: return@native BleGattAdmission.Busy
            if (operation == BleGattOperation.Discover) return@native admission(owned.discoverServices())
            val uuid =
                when (operation) {
                    is BleGattOperation.Read -> operation.characteristic
                    is BleGattOperation.Write -> operation.characteristic
                    is BleGattOperation.Subscribe -> operation.characteristic
                    BleGattOperation.Discover -> error("ble_invalid_operation")
                }
            val characteristic =
                owned.getService(profile.service)?.getCharacteristic(uuid) ?: return@native BleGattAdmission.MissingAttribute
            when (operation) {
                is BleGattOperation.Read -> {
                    if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
                        BleGattAdmission.MissingAttribute
                    } else {
                        admission(owned.readCharacteristic(characteristic))
                    }
                }

                is BleGattOperation.Write -> {
                    require(operation.data.size <= 512 && operation.mode in 1..2) { "ble_invalid_write" }
                    if (!writable(characteristic, operation.mode)) return@native BleGattAdmission.MissingAttribute
                    val value = operation.data.copyOf()
                    if (Build.VERSION.SDK_INT >=
                        33
                    ) {
                        admission(owned.writeCharacteristic(characteristic, value, operation.mode) == BluetoothStatusCodes.SUCCESS)
                    } else {
                        characteristic.writeType = operation.mode
                        characteristic.value = value
                        admission(owned.writeCharacteristic(characteristic))
                    }
                }

                is BleGattOperation.Subscribe -> {
                    require(operation.data.size <= 512) { "ble_invalid_subscription" }
                    val descriptor = characteristic.getDescriptor(operation.descriptor) ?: return@native BleGattAdmission.MissingAttribute
                    if (characteristic.properties and
                        (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) ==
                        0
                    ) {
                        return@native BleGattAdmission.MissingAttribute
                    }
                    if (!owned.setCharacteristicNotification(characteristic, true)) return@native BleGattAdmission.Busy
                    val value = operation.data.copyOf()
                    if (Build.VERSION.SDK_INT >= 33) {
                        admission(owned.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS)
                    } else {
                        descriptor.value = value
                        admission(owned.writeDescriptor(descriptor))
                    }
                }

                BleGattOperation.Discover -> {
                    error("ble_invalid_operation")
                }
            }
        }

    private fun <T> native(
        unavailable: T,
        action: () -> T,
    ): T {
        try {
            return synchronized(guard) {
                if (closed || fenced) return@synchronized unavailable
                try {
                    AndroidBleCentralPlatform.checkPermission(application)
                    action()
                } catch (
                    error: BleCentralCleanupException,
                ) {
                    throw error
                } catch (
                    _: SecurityException,
                ) {
                    fail(BleCentralFailure.Denied)
                    unavailable
                } catch (_: Exception) {
                    fail(BleCentralFailure.Io)
                    unavailable
                }
            }
        } finally {
            flushFailure()
        }
    }

    private fun enqueue(
        bytes: Int = 0,
        action: () -> Unit,
    ) {
        when (queue.offer(bytes) { if (!synchronized(guard) { closed || fenced }) action() }) {
            NativeCallbackAdmission.Overflow -> fenced = true
            NativeCallbackAdmission.ExecutorUnavailable -> fail(BleCentralFailure.Io)
            else -> Unit
        }
    }

    private fun observed(
        candidate: BluetoothGatt,
        action: () -> Unit,
    ) = native(Unit) {
        if (gatt === candidate) action()
    }

    private fun attribute(characteristic: BluetoothGattCharacteristic): UUID? =
        characteristic.uuid.takeIf {
            characteristic.service?.uuid == profile.service && gatt?.getService(profile.service)?.getCharacteristic(it) === characteristic
        }

    private fun received(
        candidate: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        success: Boolean,
        read: Boolean,
        value: () -> ByteArray?,
    ) {
        observed(candidate) {
            val uuid = attribute(characteristic) ?: return@observed
            val bytes = value()
            if (bytes != null && bytes.size > 512 || !read && bytes == null) {
                fail(BleCentralFailure.Io)
                return@observed
            }
            val owned = bytes?.copyOf()
            enqueue(owned?.size ?: 0) {
                if (read) callbacks.read(uuid, success, owned) else callbacks.notified(uuid, owned!!)
            }
        }
    }

    private fun fail(reason: BleCentralFailure) {
        synchronized(guard) {
            if (!failureDelivered && pendingFailure == null) pendingFailure = reason
            release()
        }
        flushFailure()
    }

    private fun flushFailure() {
        // A native call can synchronously invoke a callback; leave the outer handle lock first.
        if (Thread.holdsLock(guard)) return
        val reason =
            synchronized(guard) {
                pendingFailure?.also {
                    pendingFailure = null
                    failureDelivered = true
                }
            }
        if (reason != null) callbacks.failure(reason)
    }

    private fun closeGatt(owned: BluetoothGatt) {
        try {
            owned.disconnect()
        } catch (_: Exception) {
            cleanupFailed = true
        }
        try {
            owned.close()
        } catch (_: Exception) {
            cleanupFailed = true
        }
    }

    private fun release() {
        if (closed) return
        closed = true
        fenced = true
        queue.close()
        gatt.also { gatt = null }?.let(::closeGatt)
    }

    override fun close() =
        synchronized(guard) {
            release()
            if (cleanupFailed) throw BleCentralCleanupException()
        }

    private val nativeCallback =
        object : BluetoothGattCallback() {
            override fun onConnectionStateChange(
                gatt: BluetoothGatt,
                status: Int,
                newState: Int,
            ) = observed(gatt) {
                if (newState == BluetoothProfile.STATE_CONNECTED || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    enqueue { callbacks.connectionChanged(newState == BluetoothProfile.STATE_CONNECTED, status) }
                }
            }

            override fun onMtuChanged(
                gatt: BluetoothGatt,
                mtu: Int,
                status: Int,
            ) = observed(gatt) {
                enqueue { callbacks.mtuChanged(mtu, status == BluetoothGatt.GATT_SUCCESS) }
            }

            override fun onServicesDiscovered(
                gatt: BluetoothGatt,
                status: Int,
            ) = observed(gatt) {
                enqueue { callbacks.servicesDiscovered(status == BluetoothGatt.GATT_SUCCESS) }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) = observed(gatt) {
                attribute(characteristic)?.let { uuid -> enqueue { callbacks.written(uuid, status == BluetoothGatt.GATT_SUCCESS) } }
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) = observed(gatt) {
                attribute(descriptor.characteristic)?.let { uuid ->
                    val descriptorUuid = descriptor.uuid
                    enqueue { callbacks.descriptorWritten(uuid, descriptorUuid, status == BluetoothGatt.GATT_SUCCESS) }
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) = received(gatt, characteristic, status == BluetoothGatt.GATT_SUCCESS, true) { value }

            @Suppress("DEPRECATION") // API 26–32 expose only this mutable-value callback.
            override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
                received(gatt, characteristic, status == BluetoothGatt.GATT_SUCCESS, true) { characteristic.value }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) = received(gatt, characteristic, true, false) { value }

            @Suppress("DEPRECATION") // API 26–32 expose only this mutable-value callback.
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) =
                received(gatt, characteristic, true, false) { characteristic.value }
        }

    private companion object {
        fun admission(accepted: Boolean) = if (accepted) BleGattAdmission.Accepted else BleGattAdmission.Busy

        fun writable(
            characteristic: BluetoothGattCharacteristic,
            mode: Int,
        ) = characteristic.properties and
            (if (mode == 1) BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE else BluetoothGattCharacteristic.PROPERTY_WRITE) !=
            0
    }
}
