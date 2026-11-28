// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import java.util.UUID

internal sealed interface BleGattOperation {
    data object Discover : BleGattOperation

    data class Read(
        val characteristic: UUID,
    ) : BleGattOperation {
        override fun toString(): String = "BleGattRead"
    }

    data class Write(
        val characteristic: UUID,
        val data: ByteArray,
        val mode: Int,
    ) : BleGattOperation {
        override fun toString(): String = "BleGattWrite"
    }

    data class Subscribe(
        val characteristic: UUID,
        val descriptor: UUID,
        val data: ByteArray,
    ) : BleGattOperation {
        override fun toString(): String = "BleGattSubscribe"
    }
}

internal enum class BleGattAdmission { Accepted, Busy, MissingAttribute }

internal enum class BleGattFailure {
    Capacity,
    InvalidValue,
    MissingAttribute,
    RetryExhausted,
    Io,
    Denied,
    ReadFailed,
    WriteFailed,
    SubscriptionFailed,
    DiscoveryFailed,
    IncompleteDiscovery,
    Cleanup,
}

internal class BleGattCleanupException : IllegalStateException("ble_gatt_cleanup_failed")

internal fun interface BleGattScheduler {
    fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable
}
