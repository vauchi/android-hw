// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector

internal class DirectIoDeadline(
    timeoutMillis: Long,
    private val nanoTime: () -> Long,
) {
    private val started = nanoTime()
    private val budget = timeoutMillis * 1000000L

    init {
        require(timeoutMillis in 0..4294967295L) { "direct_timeout_invalid" }
    }

    fun remainingNanos(): Long {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("direct_io_cancelled")
        // Elapsed subtraction preserves nanoTime's signed wrap, unlike comparing absolute deadlines.
        val remaining = budget - (nanoTime() - started)
        if (remaining <= 0) throw SocketTimeoutException("direct_io_timeout")
        return remaining
    }

    fun await(
        selector: Selector,
        key: SelectionKey,
        interest: Int,
    ) {
        key.interestOps(interest)
        val nanos = remainingNanos()
        // select(0) waits forever; a positive fraction must round up to one millisecond.
        selector.select((nanos + 999999) / 1000000)
        selector.selectedKeys().clear()
    }
}
