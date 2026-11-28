// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class AndroidBlePeripheralPlatform(
    context: Context,
    private val limits: BlePeripheralLimits,
    private val callbacksExecutor: Executor =
        Executor { action ->
            // Always enqueue: synchronous native callbacks must not enter the host under a native lock.
            if (!Handler(Looper.getMainLooper()).post(action)) throw RejectedExecutionException("ble_callback_executor_unavailable")
        },
    private val openServer: (BluetoothManager, Context, BluetoothGattServerCallback) -> BluetoothGattServer? =
        ::openNativeServer,
) : BlePeripheralPlatform {
    private val application = context.applicationContext

    @SuppressLint("MissingPermission") // Checked before acquisition; the session rechecks every native operation.
    override fun open(profile: NativeBlePeripheralProfile, callbacks: BlePeripheralCallbacks): BlePeripheralSession? {
        if (!application.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
        checkPermissions(application)
        val manager = application.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
        val adapter = manager.adapter?.takeIf { it.isEnabled } ?: return null
        val advertiser = adapter.bluetoothLeAdvertiser ?: return null
        val session = AndroidGattPeripheralSession(application, profile, callbacks, limits, advertiser, callbacksExecutor)
        try {
            val server = openServer(manager, application, session.nativeCallback)
            if (server == null) {
                session.close()
                return null
            }
            session.attach(server)
            return session
        } catch (error: Exception) {
            session.close()
            throw error
        }
    }

    companion object {
        private fun openNativeServer(
            manager: BluetoothManager,
            application: Context,
            callback: BluetoothGattServerCallback,
        ): BluetoothGattServer? {
            if (Build.VERSION.SDK_INT >= 31 &&
                ContextCompat.checkSelfPermission(application, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException("ble_permission_denied")
            }
            return manager.openGattServer(application, callback)
        }

        fun checkPermissions(application: Context) {
            if (Build.VERSION.SDK_INT >= 31) {
                for (permission in listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)) {
                    if (ContextCompat.checkSelfPermission(application, permission) != PackageManager.PERMISSION_GRANTED) {
                        throw SecurityException("ble_permission_denied")
                    }
                }
            }
        }
    }
}
