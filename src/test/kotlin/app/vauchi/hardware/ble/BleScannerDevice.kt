// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowBluetoothLeScanner

@Implements(BluetoothLeScanner::class)
class BleScannerDevice : ShadowBluetoothLeScanner() {
    companion object {
        var starts = 0
        var failAfterStart = false
        var stopFails = false
        var stops = 0
    }

    @Implementation
    override fun startScan(
        filters: List<ScanFilter>?,
        settings: ScanSettings,
        callback: ScanCallback,
    ) {
        starts++
        super.startScan(filters, settings, callback)
        if (failAfterStart) throw SecurityException("sensitive-native-description")
    }

    @Implementation
    override fun stopScan(callback: ScanCallback) {
        stops++
        super.stopScan(callback)
        if (stopFails) error("private native cleanup state")
    }
}
