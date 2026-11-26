// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [RegistrationFailingConnectivity::class])
class NetworkCostRegistrationFailureTest {
    @Test
    fun aFailureAfterNativeRegistrationReleasesItsCallbackAndSuppressesLateSignals() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val native = shadowOf(manager) as RegistrationFailingConnectivity
        val events = mutableListOf<Event>()
        val port = AndroidNetworkCostPort(context, events::add)
        assertEquals(false, port.start())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        native.installed.onAvailable(ShadowNetwork.newInstance(42))
        native.installed.onCapabilitiesChanged(ShadowNetwork.newInstance(42), ShadowNetworkCapabilities.newInstance())
        assertEquals(
            listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), Event.NetworkCostChanged(NetworkCost.Unknown)),
            events,
        )
        port.close()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }
}
