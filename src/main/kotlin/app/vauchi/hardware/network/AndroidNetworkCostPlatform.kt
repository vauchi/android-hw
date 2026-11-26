// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import app.vauchi.contract.NetworkCost
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidNetworkCostPlatform(
    context: Context,
) : NetworkCostPlatform {
    private val application = context.applicationContext

    private fun manager(): ConnectivityManager =
        application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: error("network cost service unavailable")

    override fun currentCost(): NetworkCost {
        val service = manager()
        val network = service.activeNetwork ?: return NetworkCost.Unknown
        return costOf(service.getNetworkCapabilities(network))
    }

    override fun observe(onCost: (NetworkCost) -> Unit): AutoCloseable {
        val service = manager()
        val open = AtomicBoolean(true)
        var current = service.activeNetwork
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!open.get() || network == current) return
                    current = network
                    onCost(NetworkCost.Unknown)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    capabilities: NetworkCapabilities,
                ) {
                    if (open.get() && network == current) onCost(costOf(capabilities))
                }

                override fun onLost(network: Network) {
                    if (!open.get() || network != current) return
                    current = null
                    onCost(NetworkCost.Unknown)
                }
            }
        try {
            service.registerDefaultNetworkCallback(callback, Handler(Looper.getMainLooper()))
        } catch (failure: Exception) {
            open.set(false)
            try {
                service.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
                // A refused registration may have acquired nothing to unregister (#773).
            }
            throw failure
        }
        return AutoCloseable {
            if (open.getAndSet(false)) service.unregisterNetworkCallback(callback)
        }
    }

    private fun costOf(capabilities: NetworkCapabilities?): NetworkCost =
        when {
            capabilities == null -> NetworkCost.Unknown
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkCost.Unmetered
            else -> NetworkCost.Metered
        }
}
