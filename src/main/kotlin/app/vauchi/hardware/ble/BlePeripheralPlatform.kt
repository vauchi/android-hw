// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import java.util.UUID

internal fun interface BlePeripheralPlatform {
    fun open(
        profile: NativeBlePeripheralProfile,
        callbacks: BlePeripheralCallbacks,
    ): BlePeripheralSession?
}

internal interface BlePeripheralSession : AutoCloseable {
    fun start(): Boolean

    fun advertise()

    fun notifyCharacteristic(
        deviceId: String,
        uuid: UUID,
        value: ByteArray,
        confirm: Boolean,
    ): Boolean

    fun disconnect(deviceId: String)
}

internal interface BlePeripheralCallbacks {
    fun serviceAdded(success: Boolean)

    fun connected(deviceId: String)

    fun disconnected(
        deviceId: String,
        status: Int,
    )

    fun received(
        deviceId: String,
        uuid: UUID,
        value: ByteArray,
    )

    fun descriptorWritten(
        deviceId: String,
        characteristic: UUID,
        descriptor: UUID,
        value: ByteArray,
    )

    fun mtuChanged(
        deviceId: String,
        mtu: Int,
    )

    fun notificationSent(
        deviceId: String,
        success: Boolean,
    )

    fun failure(reason: BlePeripheralFailure)
}

internal enum class BlePeripheralFailure { Denied, Unavailable, Io, Capacity }

internal class BlePeripheralCleanupException : IllegalStateException("ble_peripheral_cleanup_failed")

/** Invoke [event] under the host's command/admission lock; null fences a stale callback. */
internal fun interface BlePeripheralEventSink {
    fun publish(event: () -> Event?): DeliveryError?
}
