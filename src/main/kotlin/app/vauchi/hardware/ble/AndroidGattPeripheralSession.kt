// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor

@SuppressLint("MissingPermission") // Native entry points and callbacks recheck permission under the handle lock.
internal class AndroidGattPeripheralSession(
    private val application: Context,
    private val profile: NativeBlePeripheralProfile,
    private val callbacks: BlePeripheralCallbacks,
    private val limits: BlePeripheralLimits,
    private val advertiser: BluetoothLeAdvertiser,
    executor: Executor,
) : BlePeripheralSession {
    private class Peer(
        val device: BluetoothDevice,
        val id: String,
    ) {
        val descriptors = mutableMapOf<Pair<UUID, UUID>, ByteArray>()
    }

    private val guard = Any()
    private var server: BluetoothGattServer? = null
    private var closed = false
    private var fenced = false
    private var started = false
    private var advertising: AdvertiseCallback? = null
    private var cleanupFailed = false
    private var pendingFailure: BlePeripheralFailure? = null
    private var failureDelivered = false
    private val peers = mutableMapOf<String, Peer>()
    private val queue =
        NativeCallbackQueue(executor, limits.callbackEvents, limits.callbackBytes) {
            fail(if (it == NativeCallbackFailure.Capacity) BlePeripheralFailure.Capacity else BlePeripheralFailure.Io)
        }

    fun attach(acquired: BluetoothGattServer) {
        synchronized(guard) {
            if (closed) {
                try {
                    acquired.close()
                } catch (_: Exception) {
                    cleanupFailed = true
                    throw BlePeripheralCleanupException()
                }
            } else {
                check(server == null) { "ble_duplicate_server" }
                server = acquired
            }
        }
    }

    override fun start(): Boolean =
        native(false) {
            if (started) return@native false
            started = true
            requireNotNull(server).addService(profile.service)
        }

    override fun advertise() {
        native(Unit) {
            if (advertising != null) return@native
            val callback =
                object : AdvertiseCallback() {
                    override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = enqueue { }

                    override fun onStartFailure(errorCode: Int) =
                        enqueue {
                            fail(
                                if (errorCode ==
                                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED
                                ) {
                                    BlePeripheralFailure.Unavailable
                                } else {
                                    BlePeripheralFailure.Io
                                },
                            )
                        }
                }
            advertising = callback
            advertiser.startAdvertising(profile.settings, profile.advertisement, callback)
        }
    }

    @Suppress("DEPRECATION") // API 26–32 lack the overload that accepts an immutable value.
    override fun notifyCharacteristic(deviceId: String, uuid: UUID, value: ByteArray, confirm: Boolean): Boolean =
        native(false) {
            val peer = peers[key(deviceId)] ?: return@native false
            val characteristic = profile.service.getCharacteristic(uuid) ?: return@native false
            if (value.size > 512) return@native false
            val owned = value.copyOf()
            if (Build.VERSION.SDK_INT >= 33) {
                requireNotNull(server).notifyCharacteristicChanged(peer.device, characteristic, confirm, owned) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                characteristic.value = owned
                requireNotNull(server).notifyCharacteristicChanged(peer.device, characteristic, confirm)
            }
        }

    override fun disconnect(deviceId: String) {
        native(Unit) { peers[key(deviceId)]?.let { requireNotNull(server).cancelConnection(it.device) } }
    }

    private fun <T> native(
        unavailable: T,
        action: () -> T,
    ): T {
        val result =
            synchronized(guard) {
                if (closed || fenced) return@synchronized unavailable
                try {
                    AndroidBlePeripheralPlatform.checkPermissions(application)
                    action()
                } catch (_: SecurityException) {
                    fail(BlePeripheralFailure.Denied)
                    unavailable
                } catch (_: Exception) {
                    fail(BlePeripheralFailure.Io)
                    unavailable
                }
            }
        flushFailure()
        return result
    }

    private fun enqueue(
        bytes: Int = 0,
        action: () -> Unit,
    ) {
        if (synchronized(guard) { closed || fenced }) return
        when (queue.offer(bytes) { if (!synchronized(guard) { closed || fenced }) action() }) {
            NativeCallbackAdmission.Overflow -> synchronized(guard) { fenced = true }
            NativeCallbackAdmission.ExecutorUnavailable -> fail(BlePeripheralFailure.Io)
            else -> Unit
        }
    }

    private fun fail(reason: BlePeripheralFailure) {
        synchronized(guard) {
            if (!failureDelivered && pendingFailure == null) pendingFailure = reason
            release()
        }
        flushFailure()
    }

    private fun flushFailure() {
        // A callback may run synchronously inside a native API on this thread.
        // Its failure is published only after the outer native call releases the handle lock.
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

    private fun release() {
        if (closed) return
        closed = true
        fenced = true
        queue.close()
        val callback = advertising.also { advertising = null }
        val acquired = server.also { server = null }
        peers.clear()
        if (callback != null) {
            try {
                advertiser.stopAdvertising(callback)
            } catch (_: Exception) {
                cleanupFailed = true
            }
        }
        if (acquired != null) {
            try {
                acquired.close()
            } catch (_: Exception) {
                cleanupFailed = true
            }
        }
    }

    override fun close() {
        synchronized(guard) {
            release()
            if (cleanupFailed) throw BlePeripheralCleanupException()
        }
    }

    private fun peer(device: BluetoothDevice): Peer? = peers[key(device.address)]

    private fun key(address: String): String = address.uppercase(Locale.ROOT)

    private fun owns(characteristic: BluetoothGattCharacteristic): Boolean =
        profile.service.getCharacteristic(characteristic.uuid) === characteristic

    private fun owns(descriptor: BluetoothGattDescriptor): Boolean =
        descriptor.characteristic?.let { owns(it) && it.getDescriptor(descriptor.uuid) === descriptor } == true

    private fun respond(
        device: BluetoothDevice,
        request: Int,
        status: Int,
        offset: Int,
        value: ByteArray?,
    ): Boolean {
        if (requireNotNull(server).sendResponse(device, request, status, offset, value)) return true
        fail(BlePeripheralFailure.Io)
        return false
    }

    private fun read(
        device: BluetoothDevice,
        request: Int,
        offset: Int,
        value: ByteArray?,
        readable: Boolean,
    ) {
        val status =
            when {
                peer(device) == null -> BluetoothGatt.GATT_FAILURE
                !readable || value == null -> BluetoothGatt.GATT_READ_NOT_PERMITTED
                offset < 0 || offset > value.size -> BluetoothGatt.GATT_INVALID_OFFSET
                else -> BluetoothGatt.GATT_SUCCESS
            }
        respond(
            device,
            request,
            status,
            offset,
            if (status ==
                BluetoothGatt.GATT_SUCCESS
            ) {
                value!!.copyOfRange(offset, value.size)
            } else {
                null
            },
        )
    }

    private fun writeStatus(
        device: BluetoothDevice,
        prepared: Boolean,
        offset: Int,
        value: ByteArray?,
        writable: Boolean,
    ): Int =
        when {
            peer(device) == null -> BluetoothGatt.GATT_FAILURE
            !writable -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
            prepared -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
            offset != 0 -> BluetoothGatt.GATT_INVALID_OFFSET
            value == null -> BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH
            else -> BluetoothGatt.GATT_SUCCESS
        }

    private fun snapshot(value: ByteArray): ByteArray? = if (value.size <= 512) value.copyOf() else null

    val nativeCallback =
        object : BluetoothGattServerCallback() {
            override fun onServiceAdded(
                status: Int,
                service: BluetoothGattService,
            ) = enqueue {
                val success = native<Boolean?>(null) { service === profile.service && status == BluetoothGatt.GATT_SUCCESS }
                if (success != null) callbacks.serviceAdded(success)
            }

            override fun onConnectionStateChange(
                device: BluetoothDevice,
                status: Int,
                newState: Int,
            ) = enqueue {
                val event =
                    native<(() -> Unit)?>(null) {
                        val id = device.address
                        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                            if (peers.containsKey(key(id))) return@native null
                            if (peers.size >= limits.peers) {
                                requireNotNull(server).cancelConnection(device)
                                return@native null
                            }
                            peers[key(id)] = Peer(device, id)
                            val notification: () -> Unit = { callbacks.connected(id) }
                            notification
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                            val removed = peers.remove(key(id)) ?: return@native null
                            val notification: () -> Unit = { callbacks.disconnected(removed.id, status) }
                            notification
                        } else {
                            null
                        }
                    }
                event?.invoke()
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) = enqueue {
                native(Unit) {
                    read(
                        device,
                        requestId,
                        offset,
                        profile.initialCharacteristicValue(characteristic.uuid),
                        owns(characteristic) && characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 &&
                            characteristic.permissions and BluetoothGattCharacteristic.PERMISSION_READ != 0,
                    )
                }
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor,
            ) = enqueue {
                native(Unit) {
                    val key = descriptor.characteristic.uuid to descriptor.uuid
                    val value = peer(device)?.descriptors?.get(key) ?: profile.initialDescriptorValue(key.first, key.second)
                    read(
                        device,
                        requestId,
                        offset,
                        value,
                        owns(descriptor) && descriptor.permissions and BluetoothGattDescriptor.PERMISSION_READ != 0,
                    )
                }
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray,
            ) {
                val owned = snapshot(value)
                enqueue(owned?.size ?: 0) {
                    val observation =
                        native<(() -> Unit)?>(null) {
                            val writable =
                                owns(characteristic) && characteristic.permissions and BluetoothGattCharacteristic.PERMISSION_WRITE != 0 &&
                                    characteristic.properties and
                                    (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) !=
                                    0
                            val status = writeStatus(device, preparedWrite, offset, owned, writable)
                            if (responseNeeded && !respond(device, requestId, status, offset, null)) return@native null
                            if (status != BluetoothGatt.GATT_SUCCESS) return@native null
                            val id = requireNotNull(peer(device)).id
                            val notification: () -> Unit = { callbacks.received(id, characteristic.uuid, requireNotNull(owned)) }
                            notification
                        }
                    observation?.invoke()
                }
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray,
            ) {
                val owned = snapshot(value)
                enqueue(owned?.size ?: 0) {
                    val observation =
                        native<(() -> Unit)?>(null) {
                            val status =
                                writeStatus(
                                    device,
                                    preparedWrite,
                                    offset,
                                    owned,
                                    owns(descriptor) && descriptor.permissions and BluetoothGattDescriptor.PERMISSION_WRITE != 0,
                                )
                            if (responseNeeded && !respond(device, requestId, status, offset, null)) return@native null
                            if (status != BluetoothGatt.GATT_SUCCESS) return@native null
                            val peer = requireNotNull(peer(device))
                            val characteristic = descriptor.characteristic.uuid
                            val value = requireNotNull(owned)
                            peer.descriptors[characteristic to descriptor.uuid] = value
                            val notification: () -> Unit = { callbacks.descriptorWritten(peer.id, characteristic, descriptor.uuid, value) }
                            notification
                        }
                    observation?.invoke()
                }
            }

            override fun onExecuteWrite(
                device: BluetoothDevice,
                requestId: Int,
                execute: Boolean,
            ) = enqueue {
                native(Unit) { respond(device, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null) }
            }

            override fun onMtuChanged(
                device: BluetoothDevice,
                mtu: Int,
            ) = enqueue {
                val id = native<String?>(null) { peer(device)?.id }
                if (id != null) callbacks.mtuChanged(id, mtu)
            }

            override fun onNotificationSent(
                device: BluetoothDevice,
                status: Int,
            ) = enqueue {
                // A disconnected link can still own a quarantined native completion.
                val id = native<String?>(null) { device.address }
                if (id != null) callbacks.notificationSent(id, status == BluetoothGatt.GATT_SUCCESS)
            }
        }
}
