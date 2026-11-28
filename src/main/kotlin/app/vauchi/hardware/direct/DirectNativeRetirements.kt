// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.util.concurrent.CountDownLatch

/** Register under the session's detach lock, then close and await outside that lock. */
internal class DirectNativeRetirements(
    private val signal: DirectCleanupSignal,
) {
    class Retirement(
        val resources: List<AutoCloseable>,
    ) {
        val owner: Thread = Thread.currentThread()
        val finished = CountDownLatch(1)
    }

    private val guard = Any()
    private val pending = mutableSetOf<Retirement>()

    fun retire(resources: List<AutoCloseable>): Retirement? =
        if (resources.isEmpty()) null else Retirement(resources).also { synchronized(guard) { pending.add(it) } }

    fun release(retirement: Retirement?): Boolean {
        if (retirement == null) return true
        var clean = true
        try {
            for (resource in retirement.resources) {
                try {
                    resource.close()
                } catch (_: Exception) {
                    clean = false
                    signal.failed()
                }
            }
        } finally {
            synchronized(guard) { pending.remove(retirement) }
            retirement.finished.countDown()
        }
        return clean
    }

    fun await() {
        while (true) {
            val closing = synchronized(guard) { pending.toList() }
            if (closing.isEmpty()) return
            for (retirement in closing) {
                if (retirement.owner === Thread.currentThread()) {
                    signal.failed()
                    throw DirectSessionCleanupException()
                }
                try {
                    retirement.finished.await()
                } catch (_: InterruptedException) {
                    signal.failed()
                    Thread.currentThread().interrupt()
                    throw DirectSessionCleanupException()
                }
            }
        }
    }
}
