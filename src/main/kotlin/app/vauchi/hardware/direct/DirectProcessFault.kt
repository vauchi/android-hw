// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

internal class DirectProcessFault(
    private val maximumOwners: Int = 32,
) : DirectCleanupSignal {
    init {
        require(maximumOwners in 1..1024) { "invalid direct owner budget" }
    }

    private val failure = AtomicBoolean()
    private val main = Handler(Looper.getMainLooper())
    private val guard = Any()
    private val owners = mutableSetOf<WeakReference<DirectRuntime>>()
    val isFailed: Boolean get() = failure.get()

    fun watch(runtime: DirectRuntime): AutoCloseable? {
        val reference = WeakReference(runtime)
        synchronized(guard) {
            owners.removeAll { it.get() == null }
            if (failure.get() || owners.size >= maximumOwners) return null
            owners.add(reference)
        }
        return AutoCloseable { synchronized(guard) { owners.remove(reference) } }
    }

    override fun failed() {
        // Native locks see only an atomic fault and one deferred, bounded weak broadcast.
        if (failure.compareAndSet(false, true)) {
            main.post {
                val targets = synchronized(guard) { owners.toList().also { owners.clear() } }
                for (target in targets) target.get()?.notifyCleanup()
            }
        }
    }

    companion object {
        val process = DirectProcessFault()
    }
}
