// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothGatt

@Implements(BluetoothGatt::class)
class BleCentralGatt : ShadowBluetoothGatt() {
    companion object {
        val mtuRequests = mutableListOf<Int>()
        val writes = mutableListOf<Pair<Int, ByteArray>>()
        val descriptors = mutableListOf<ByteArray>()
        var reads = 0
        var discoveries = 0
        var disconnects = 0
        var closes = 0
        var accepted = true
        var closeFails = false

        fun reset() {
            mtuRequests.clear()
            writes.clear()
            descriptors.clear()
            reads = 0
            discoveries = 0
            disconnects = 0
            closes = 0
            accepted = true
            closeFails = false
        }
    }

    @Implementation public override fun requestMtu(mtu: Int): Boolean {
        mtuRequests.add(mtu)
        return accepted
    }

    @Implementation public override fun discoverServices(): Boolean {
        discoveries++
        if (!accepted) return false
        super.discoverServices()
        return true
    }

    @Implementation public override fun setCharacteristicNotification(
        characteristic: BluetoothGattCharacteristic,
        enable: Boolean,
    ): Boolean = accepted

    @Implementation fun readCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        reads++
        return accepted
    }

    @Implementation public override fun disconnect() {
        disconnects++
        super.disconnect()
    }

    @Implementation public override fun close() {
        closes++
        super.close()
        if (closeFails) error("private cleanup detail")
    }

    @Implementation(maxSdk = 32)
    @Suppress("DEPRECATION")
    public override fun writeCharacteristic(characteristic: BluetoothGattCharacteristic): Boolean {
        writes.add(characteristic.writeType to characteristic.value.copyOf())
        return accepted
    }

    @Implementation(minSdk = 33)
    public override fun writeCharacteristic(
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int,
    ): Int {
        writes.add(writeType to value.copyOf())
        return if (accepted) 0 else 1
    }

    @Implementation(maxSdk = 32)
    @Suppress("DEPRECATION")
    public override fun writeDescriptor(descriptor: BluetoothGattDescriptor): Boolean {
        descriptors.add(descriptor.value.copyOf())
        return accepted
    }

    @Implementation(minSdk = 33)
    public override fun writeDescriptor(
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Int {
        descriptors.add(value.copyOf())
        return if (accepted) 0 else 1
    }
}
