// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.content.Context
import app.vauchi.contract.Event

/** Core retains listener and peer policy; this port observes native interface addresses. */
class AndroidLocalAddressPort internal constructor(
    private val platform: LocalAddressPlatform,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    constructor(context: Context, onEvent: (Event) -> Unit) : this(AndroidLocalAddressPlatform(context), onEvent)

    private class Watch {
        var lease: AutoCloseable? = null
        var published = false
        var last: String? = null
    }

    private val guard = Any()
    private var closed = false
    private var active: Watch? = null
    private var generation = Any()

    fun start(): Boolean =
        synchronized(guard) {
            if (closed) return false
            if (active != null) return true
            val watch = Watch()
            active = watch
            generation = watch
            val lease =
                try {
                    platform.observe { address ->
                        synchronized(guard) {
                            if (!closed && active === watch) publish(watch, address)
                        }
                    }
                } catch (failure: Exception) {
                    if (!closed && active === watch) {
                        active = null
                        if (failure is LocalAddressCleanupFailed) closed = true
                        onEvent(Event.HardwareError("local_address_start_failed", "local_address"))
                        if (generation === watch) onEvent(Event.LocalNetworkAddressChanged(null))
                    }
                    return false
                }
            // Admission can close the owner before native registration returns its lease (#773).
            if (closed || active !== watch) {
                release(lease, report = !closed)
                return false
            }
            watch.lease = lease
            if (!watch.published) publish(watch, null)
            !closed && active === watch
        }

    fun stop() {
        synchronized(guard) {
            val previous = active
            active = null
            generation = Any()
            release(previous?.lease, report = true)
        }
    }

    override fun close() {
        synchronized(guard) {
            closed = true
            val previous = active
            active = null
            // Explicit close also fences fallback delivery after failed native cleanup (#773).
            generation = Any()
            release(previous?.lease, report = false)
        }
    }

    private fun publish(
        watch: Watch,
        address: String?,
    ) {
        if (watch.published && watch.last == address) return
        watch.last = address
        watch.published = true
        onEvent(Event.LocalNetworkAddressChanged(address))
    }

    private fun release(
        lease: AutoCloseable?,
        report: Boolean,
    ) {
        try {
            lease?.close()
        } catch (_: Exception) {
            closed = true
            if (report) onEvent(Event.HardwareError("local_address_stop_failed", "local_address"))
        }
    }
}
