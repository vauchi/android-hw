// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.bluetooth.BluetoothDevice
import java.util.Locale

internal class NativeBleDeviceCache(
    private val maximum: Int,
) : AutoCloseable {
    private val guard = Any()
    private val devices = LinkedHashMap<String, BluetoothDevice>(16, 0.75f, true)
    private var closed = false

    init {
        require(maximum in 1..4096) { "invalid BLE native-device budget" }
    }

    fun remember(
        deviceId: String,
        device: BluetoothDevice,
    ): Boolean {
        val key = key(deviceId) ?: return false
        return synchronized(guard) {
            if (closed) return@synchronized false
            devices[key] = device
            if (devices.size > maximum) {
                val oldest = devices.keys.iterator()
                oldest.next()
                oldest.remove()
            }
            true
        }
    }

    fun find(deviceId: String): BluetoothDevice? {
        val key = key(deviceId) ?: return null
        return synchronized(guard) { if (closed) null else devices[key] }
    }

    fun clear() = synchronized(guard) { devices.clear() }

    override fun close() {
        synchronized(guard) {
            closed = true
            devices.clear()
        }
    }

    private fun key(value: String): String? {
        if (value.length !in 1..128 || value.any(Char::isISOControl) || value.toByteArray(Charsets.UTF_8).size > 128) return null
        return value.uppercase(Locale.ROOT)
    }
}
