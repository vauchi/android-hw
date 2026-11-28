// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattService
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGattServer

@Implements(BluetoothGattServer::class)
class BlePeripheralDevice : ShadowBluetoothGattServer() {
    data class Response(
        val request: Int,
        val status: Int,
        val offset: Int,
        val value: ByteArray?,
    )

    companion object {
        val responses = mutableListOf<Response>()
        val notifications = mutableListOf<ByteArray>()
        var responseAccepted = true
        var notificationAccepted = true
        var closes = 0
        var closeFails = false
        var serviceAccepted = true

        fun reset() {
            responses.clear()
            notifications.clear()
            responseAccepted = true
            notificationAccepted = true
            closes = 0
            closeFails = false
            serviceAccepted = true
        }
    }

    @Implementation
    public override fun sendResponse(
        device: BluetoothDevice,
        requestId: Int,
        status: Int,
        offset: Int,
        value: ByteArray?,
    ): Boolean {
        BlePeripheralDevice.responses.add(Response(requestId, status, offset, value?.copyOf()))
        return responseAccepted
    }

    @Implementation
    public override fun addService(service: BluetoothGattService): Boolean = serviceAccepted && super.addService(service)

    @Implementation
    public override fun close() {
        closes++
        super.close()
        if (closeFails) error("private native cleanup failure")
    }

    @Implementation(maxSdk = 32)
    @Suppress("DEPRECATION")
    fun notifyCharacteristicChanged(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        confirm: Boolean,
    ): Boolean {
        notifications.add(characteristic.value.copyOf())
        return notificationAccepted
    }

    @Implementation(minSdk = 33)
    fun notifyCharacteristicChanged(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic,
        confirm: Boolean,
        value: ByteArray,
    ): Int {
        notifications.add(value.copyOf())
        return if (notificationAccepted) 0 else 1
    }
}
