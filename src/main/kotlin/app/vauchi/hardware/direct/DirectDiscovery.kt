// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

internal enum class DirectDiscoveryFailure { Denied, Unavailable, Io, Capacity, Cleanup }

internal class DirectDiscoveryCleanupException : IllegalStateException("direct_discovery_cleanup_failed")

/** Called under native locks: record a fault idempotently without entering the host or Core. */
internal fun interface DirectCleanupSignal {
    fun failed()
}

internal interface DirectDiscoverySession : AutoCloseable {
    fun start(): Boolean
}
