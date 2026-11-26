// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.content.Context
import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost

class AndroidNetworkCostPort internal constructor(
    private val platform: NetworkCostPlatform,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    constructor(context: Context, onEvent: (Event) -> Unit) : this(AndroidNetworkCostPlatform(context), onEvent)

    private class Watch {
        var lease: AutoCloseable? = null
        var last: NetworkCost? = null
    }

    private val guard = Any()
    private var closed = false
    private var active: Watch? = null
    private var generation = Any()

    fun currentCost(): NetworkCost =
        synchronized(guard) {
            if (closed) return NetworkCost.Unknown
            try {
                platform.currentCost()
            } catch (_: Exception) {
                NetworkCost.Unknown
            }
        }

    fun start(): Boolean =
        synchronized(guard) {
            if (closed) return false
            if (active != null) return true
            val watch = Watch()
            active = watch
            generation = watch
            val lease =
                try {
                    platform.observe { cost ->
                        synchronized(guard) {
                            if (!closed && active === watch) publish(watch, cost)
                        }
                    }
                } catch (_: Exception) {
                    if (!closed && active === watch) {
                        active = null
                        onEvent(Event.HardwareError("network_cost_start_failed", "network_cost"))
                        if (!closed && generation === watch) onEvent(Event.NetworkCostChanged(NetworkCost.Unknown))
                    }
                    return false
                }
            // A registration callback can stop its owner before the native lease returns (#773).
            if (closed || active !== watch) {
                release(lease, report = !closed)
                return false
            }
            watch.lease = lease
            if (watch.last == null) {
                val cost =
                    try {
                        platform.currentCost()
                    } catch (_: Exception) {
                        onEvent(Event.HardwareError("network_cost_read_failed", "network_cost"))
                        NetworkCost.Unknown
                    }
                if (!closed && active === watch) publish(watch, cost)
            }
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
            if (closed) return
            closed = true
            val previous = active
            active = null
            generation = Any()
            release(previous?.lease, report = false)
        }
    }

    private fun publish(
        watch: Watch,
        cost: NetworkCost,
    ) {
        if (watch.last == cost) return
        watch.last = cost
        onEvent(Event.NetworkCostChanged(cost))
    }

    private fun release(
        lease: AutoCloseable?,
        report: Boolean,
    ) {
        try {
            lease?.close()
        } catch (_: Exception) {
            closed = true
            if (report) onEvent(Event.HardwareError("network_cost_stop_failed", "network_cost"))
        }
    }
}
