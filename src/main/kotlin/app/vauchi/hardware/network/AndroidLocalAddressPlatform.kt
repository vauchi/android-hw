// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address

internal class AndroidLocalAddressPlatform(
    context: Context,
) : LocalAddressPlatform {
    private val application = context.applicationContext

    override fun observe(onAddress: (String?) -> Unit): AutoCloseable {
        val service =
            application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: error("local address service unavailable")
        val guard = Any()
        var open = true
        val addresses = linkedMapOf<Network, String?>()

        fun update(change: () -> Boolean) {
            val address =
                synchronized(guard) {
                    if (!open || !change()) return
                    addresses.values.firstOrNull { it != null }
                }
            // Do not call into the owner under the native lock; worker close takes the opposite path (#773).
            onAddress(address)
        }

        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) =
                    update {
                        if (addresses.containsKey(network)) {
                            false
                        } else {
                            addresses[network] = null
                            true
                        }
                    }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    properties: LinkProperties,
                ) = update {
                    if (!addresses.containsKey(network)) {
                        false
                    } else {
                        addresses[network] =
                            properties.linkAddresses
                                .asSequence()
                                .map { it.address }
                                .filterIsInstance<Inet4Address>()
                                .firstOrNull { it.isSiteLocalAddress }
                                ?.hostAddress
                        true
                    }
                }

                override fun onLost(network: Network) =
                    update {
                        if (!addresses.containsKey(network)) {
                            false
                        } else {
                            addresses.remove(network)
                            true
                        }
                    }
            }
        val request =
            NetworkRequest
                .Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
        try {
            service.registerNetworkCallback(request, callback, Handler(Looper.getMainLooper()))
        } catch (failure: Exception) {
            synchronized(guard) {
                open = false
                addresses.clear()
            }
            try {
                service.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // Failed registration may not have installed a callback (#773).
            } catch (_: Exception) {
                throw LocalAddressCleanupFailed()
            }
            throw failure
        }
        return AutoCloseable {
            val retire =
                synchronized(guard) {
                    if (!open) {
                        false
                    } else {
                        open = false
                        addresses.clear()
                        true
                    }
                }
            if (retire) service.unregisterNetworkCallback(callback)
        }
    }
}
