// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import java.util.UUID

internal fun interface BleCentralPlatform {
    fun open(
        deviceId: String,
        profile: NativeBleCentralProfile,
        callbacks: BleCentralCallbacks,
    ): BleCentralSession?
}

internal interface BleCentralSession : AutoCloseable {
    fun start(): Boolean

    fun requestMtu(mtu: Int): Boolean

    fun isComplete(): Boolean

    fun perform(operation: BleGattOperation): BleGattAdmission
}

internal interface BleCentralCallbacks {
    fun connectionChanged(
        connected: Boolean,
        status: Int,
    )

    fun mtuChanged(
        mtu: Int,
        success: Boolean,
    )

    fun servicesDiscovered(success: Boolean)

    fun written(
        characteristic: UUID,
        success: Boolean,
    )

    fun read(
        characteristic: UUID,
        success: Boolean,
        value: ByteArray?,
    )

    fun descriptorWritten(
        characteristic: UUID,
        descriptor: UUID,
        success: Boolean,
    )

    fun notified(
        characteristic: UUID,
        value: ByteArray,
    )

    fun failure(reason: BleCentralFailure)
}

internal enum class BleCentralFailure { Denied, Unavailable, Io, Capacity }

internal class BleCentralCleanupException : IllegalStateException("ble_central_cleanup_failed")
