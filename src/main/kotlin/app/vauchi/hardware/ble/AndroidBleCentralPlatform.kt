// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class AndroidBleCentralPlatform(
    context: Context,
    private val limits: BleCentralLimits,
    private val scannedDevice: (String) -> BluetoothDevice?,
    private val executor: Executor =
        Executor {
            if (!Handler(Looper.getMainLooper()).post(it)) throw RejectedExecutionException("ble_callback_executor_unavailable")
        },
    private val connect: (BluetoothDevice, Context, BluetoothGattCallback) -> BluetoothGatt? = ::connectNative,
) : BleCentralPlatform {
    private val application = context.applicationContext

    @SuppressLint("MissingPermission") // Checked before selection; the session checks again before every native operation.
    override fun open(deviceId: String, profile: NativeBleCentralProfile, callbacks: BleCentralCallbacks): BleCentralSession? {
        if (!application.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
        checkPermission(application)
        val adapter =
            (application.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter
                ?.takeIf { it.isEnabled } ?: return null
        val device =
            scannedDevice(deviceId) ?: run {
                require(BluetoothAdapter.checkBluetoothAddress(deviceId)) { "ble_invalid_peer" }
                adapter.getRemoteDevice(deviceId)
            }
        return AndroidGattCentralSession(application, device, profile, callbacks, limits, executor, connect)
    }

    companion object {
        fun checkPermission(application: Context) {
            if (Build.VERSION.SDK_INT >= 31 &&
                ContextCompat.checkSelfPermission(application, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("ble_permission_denied")
            }
        }

        @SuppressLint("MissingPermission") // This final acquisition check also covers permission loss after device selection.
        private fun connectNative(device: BluetoothDevice, application: Context, callback: BluetoothGattCallback): BluetoothGatt? {
            checkPermission(application)
            return device.connectGatt(application, false, callback, BluetoothDevice.TRANSPORT_LE)
        }
    }
}
