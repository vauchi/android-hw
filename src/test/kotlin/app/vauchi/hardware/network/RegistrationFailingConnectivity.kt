// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.net.ConnectivityManager
import android.os.Handler
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowConnectivityManager

@Implements(ConnectivityManager::class)
class RegistrationFailingConnectivity : ShadowConnectivityManager() {
    lateinit var installed: ConnectivityManager.NetworkCallback

    @Implementation
    override fun registerDefaultNetworkCallback(
        callback: ConnectivityManager.NetworkCallback,
        handler: Handler,
    ) {
        super.registerDefaultNetworkCallback(callback, handler)
        installed = callback
        throw SecurityException("private/path secret")
    }
}
