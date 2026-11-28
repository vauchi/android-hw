// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

internal enum class DirectFailure { Denied, Unavailable, Io, Capacity, Timeout, Cleanup }

internal class DirectSessionCleanupException : IllegalStateException("direct_cleanup_failed")

internal interface DirectCallbacks {
    fun received(bytes: ByteArray)

    fun failed(reason: DirectFailure)
}

/** Returned unstarted; closing a lease must fence even a subsequent start call. */
internal interface DirectSession : AutoCloseable {
    fun start(): Boolean
}

internal fun interface DirectPlatform {
    fun open(
        request: NativeDirectRequest,
        callbacks: DirectCallbacks,
        cleanup: DirectCleanupSignal,
    ): DirectSession?
}
