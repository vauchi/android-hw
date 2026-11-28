// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothLeAdvertiser

@Implements(BluetoothLeAdvertiser::class)
class BlePeripheralAdvertiser : ShadowBluetoothLeAdvertiser() {
    companion object {
        var callback: AdvertiseCallback? = null
    }

    @Implementation
    public override fun startAdvertising(
        settings: AdvertiseSettings,
        data: AdvertiseData,
        callback: AdvertiseCallback,
    ) {
        BlePeripheralAdvertiser.callback = callback
        super.startAdvertising(settings, data, callback)
    }
}
