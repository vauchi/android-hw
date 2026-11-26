// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import app.vauchi.contract.NetworkCost

internal class NetworkCostDevice : NetworkCostPlatform {
    var cost = NetworkCost.Metered
    var readFailure: Exception? = null
    var observeFailure: Exception? = null
    var closeFailure: Exception? = null
    var immediate: NetworkCost? = null
    var subscriptions = 0
    val callbacks = mutableListOf<(NetworkCost) -> Unit>()

    override fun currentCost(): NetworkCost {
        readFailure?.let { throw it }
        return cost
    }

    override fun observe(onCost: (NetworkCost) -> Unit): AutoCloseable {
        callbacks.add(onCost)
        immediate?.let(onCost)
        observeFailure?.let { throw it }
        subscriptions++
        return AutoCloseable {
            closeFailure?.let { throw it }
            subscriptions--
        }
    }

    fun emit(cost: NetworkCost) = callbacks.last().invoke(cost)
}
