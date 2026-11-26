// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.wakeup

internal class ManualWakeupScheduler : WakeupScheduler {
    var time = 0L
    var accepts = true
    var postFailure: Exception? = null
    var cancelFailure: Exception? = null
    val callbacks = mutableListOf<Runnable>()
    private val pending = mutableMapOf<Runnable, Long>()

    override fun nowMillis(): Long = time

    override fun post(
        delayMillis: Long,
        callback: Runnable,
    ): Boolean {
        postFailure?.let { throw it }
        callbacks.add(callback)
        if (accepts) pending[callback] = time + delayMillis
        return accepts
    }

    override fun cancel(callback: Runnable) {
        cancelFailure?.let { throw it }
        pending.remove(callback)
    }

    fun advance(millis: Long) {
        val end = time + millis
        while (true) {
            val next = pending.minByOrNull { it.value } ?: break
            if (next.value > end) break
            time = next.value
            pending.remove(next.key)
            next.key.run()
        }
        time = end
    }
}
