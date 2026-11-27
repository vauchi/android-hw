// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.net.ConnectivityManager
import android.net.NetworkRequest
import android.os.Handler
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager

@Implements(ConnectivityManager::class)
class LocalAddressConnectivity : ShadowConnectivityManager() {
    lateinit var request: NetworkRequest
    var registrationFailure: Exception? = null
    var unregistrationFailure: Exception? = null
    var onRegister: (ConnectivityManager.NetworkCallback) -> Unit = {}

    @Implementation
    override fun registerNetworkCallback(
        request: NetworkRequest,
        callback: ConnectivityManager.NetworkCallback,
        handler: Handler,
    ) {
        super.registerNetworkCallback(request, callback, handler)
        this.request = request
        onRegister(callback)
        registrationFailure?.let { throw it }
    }

    @Implementation
    override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
        unregistrationFailure?.let { throw it }
        super.unregisterNetworkCallback(callback)
    }
}
