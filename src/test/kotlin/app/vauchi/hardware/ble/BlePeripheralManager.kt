// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothManager

@Implements(BluetoothManager::class)
class BlePeripheralManager : ShadowBluetoothManager() {
    companion object {
        var acquired: BluetoothGattServer? = null
    }

    @Implementation
    public override fun openGattServer(
        context: Context,
        callback: BluetoothGattServerCallback,
        transport: Int,
    ): BluetoothGattServer? = super.openGattServer(context, callback, transport).also { acquired = it }

    @Implementation(minSdk = 31)
    public override fun openGattServer(
        context: Context,
        callback: BluetoothGattServerCallback,
        transport: Int,
        eattSupport: Boolean,
    ): BluetoothGattServer? = super.openGattServer(context, callback, transport, eattSupport).also { acquired = it }
}
