// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import java.util.ArrayDeque
import java.util.concurrent.Executor

internal enum class NativeCallbackAdmission { Accepted, Closed, Overflow, ExecutorUnavailable }

internal enum class NativeCallbackFailure { Capacity, Callback }

/** One scheduled drain and bounded owned callbacks, with a reserved terminal signal. */
internal class NativeCallbackQueue(
    private val executor: Executor,
    private val maximumEvents: Int,
    private val maximumBytes: Int,
    private val onFailure: (NativeCallbackFailure) -> Unit,
) : AutoCloseable {
    private class Work(
        val bytes: Int,
        val failure: Boolean,
        val action: () -> Unit,
    )

    private val monitor = Any()
    private val pending = ArrayDeque<Work>()
    private var running: Work? = null
    private var pendingBytes = 0L
    private var scheduled = false
    private var terminal = false
    private var closed = false

    init {
        require(maximumEvents > 0 && maximumBytes > 0) { "invalid native callback budget" }
    }

    fun offer(
        bytes: Int,
        action: () -> Unit,
    ): NativeCallbackAdmission {
        var schedule = false
        val result =
            synchronized(monitor) {
                if (closed || terminal) return NativeCallbackAdmission.Closed
                val result =
                    if (bytes < 0 || bytes > maximumBytes ||
                        pending.size + (if (running == null) 0 else 1) >= maximumEvents ||
                        pendingBytes + bytes > maximumBytes
                    ) {
                        abort(NativeCallbackFailure.Capacity)
                        NativeCallbackAdmission.Overflow
                    } else {
                        pending.addLast(Work(bytes, false, action))
                        pendingBytes += bytes
                        NativeCallbackAdmission.Accepted
                    }
                if (!scheduled) {
                    scheduled = true
                    schedule = true
                }
                result
            }
        if (schedule) {
            try {
                executor.execute(::drain)
            } catch (_: Exception) {
                close()
                return NativeCallbackAdmission.ExecutorUnavailable
            }
        }
        return result
    }

    private fun abort(reason: NativeCallbackFailure) {
        if (closed || terminal) return
        terminal = true
        pending.clear()
        pendingBytes = running?.bytes?.toLong() ?: 0
        pending.addLast(Work(0, true) { onFailure(reason) })
    }

    private fun drain() {
        while (true) {
            val work =
                synchronized(monitor) {
                    if (closed || pending.isEmpty()) {
                        scheduled = false
                        return
                    }
                    pending.removeFirst().also { running = it }
                }
            try {
                work.action()
            } catch (_: Exception) {
                synchronized(monitor) {
                    if (work.failure) close() else abort(NativeCallbackFailure.Callback)
                }
            } finally {
                synchronized(monitor) {
                    pendingBytes -= work.bytes
                    running = null
                    if (work.failure) close()
                }
            }
        }
    }

    override fun close() {
        synchronized(monitor) {
            closed = true
            terminal = true
            pending.clear()
            pendingBytes = running?.bytes?.toLong() ?: 0
        }
    }
}
