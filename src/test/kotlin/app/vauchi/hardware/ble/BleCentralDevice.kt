// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Context
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothDevice

@Implements(BluetoothDevice::class)
class BleCentralDevice : ShadowBluetoothDevice() {
    companion object {
        var acquired: BluetoothGatt? = null
        var context: Context? = null
        var autoConnect: Boolean? = null
        var transport: Int? = null
    }

    @Implementation
    public override fun connectGatt(
        context: Context,
        autoConnect: Boolean,
        callback: BluetoothGattCallback,
        transport: Int,
    ): BluetoothGatt =
        super.connectGatt(context, autoConnect, callback, transport).also {
            acquired = it
            BleCentralDevice.context = context
            BleCentralDevice.autoConnect = autoConnect
            BleCentralDevice.transport = transport
        }
}
