// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidNetworkCostNativeTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val wifi = ShadowNetwork.newInstance(1)
    private val mobile = ShadowNetwork.newInstance(0)
    private val events = mutableListOf<Event>()
    private val port = AndroidNetworkCostPort(context, events::add)

    private fun capabilities(unmetered: Boolean) =
        ShadowNetworkCapabilities.newInstance().also {
            val shadow = shadowOf(it)
            shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            if (unmetered) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

    @Suppress("DEPRECATION") // Robolectric's active-network fixture uses NetworkInfo (#773).
    private fun activate(network: Network, type: Int, unmetered: Boolean) {
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, true)
        native.addNetwork(network, info)
        native.setActiveNetworkInfo(info)
        native.setNetworkCapabilities(network, capabilities(unmetered))
    }

    private fun cost(value: NetworkCost) = Event.NetworkCostChanged(value)

    @Before
    fun resetNetworks() {
        native.clearAllNetworks()
    }

    @Test
    fun snapshotsUseTheOsMeteringFactRatherThanTransportNames() {
        assertEquals(NetworkCost.Unknown, port.currentCost())
        activate(wifi, 1, unmetered = false)
        assertEquals(wifi, manager.activeNetwork)
        assertEquals(NetworkCost.Metered, port.currentCost())
        activate(mobile, 0, unmetered = true)
        assertEquals(mobile, manager.activeNetwork)
        assertEquals(NetworkCost.Unmetered, port.currentCost())
        native.setNetworkCapabilities(mobile, null)
        assertEquals(NetworkCost.Unknown, port.currentCost())
        assertEquals(emptyList<Event>(), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        port.close()
    }

    @Test
    fun nativeCapabilityChangesAndLossProduceCanonicalFacts() {
        activate(wifi, 1, unmetered = false)
        assertEquals(true, port.start())
        assertEquals(listOf(cost(NetworkCost.Metered)), events)
        val callback = native.networkCallbacks.single()
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = true))
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = true))
        callback.onLost(wifi)
        assertEquals(listOf(cost(NetworkCost.Metered), cost(NetworkCost.Unmetered), cost(NetworkCost.Unknown)), events)
        port.close()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun lossAndCapabilitiesFromThePriorDefaultCannotOverwriteTheNewDefault() {
        activate(wifi, 1, unmetered = true)
        port.start()
        val callback = native.networkCallbacks.single()
        activate(mobile, 0, unmetered = false)
        callback.onAvailable(mobile)
        callback.onCapabilitiesChanged(mobile, capabilities(unmetered = false))
        callback.onLost(wifi)
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = true))
        assertEquals(listOf(cost(NetworkCost.Unmetered), cost(NetworkCost.Unknown), cost(NetworkCost.Metered)), events)
        assertEquals(NetworkCost.Metered, port.currentCost())
        port.close()
    }

    @Test
    fun aNewlyAvailableNetworkHasUnknownCostUntilItsCapabilitiesArrive() {
        assertEquals(true, port.start())
        val callback = native.networkCallbacks.single()
        callback.onAvailable(wifi)
        assertEquals(listOf(cost(NetworkCost.Unknown)), events)
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = false))
        assertEquals(listOf(cost(NetworkCost.Unknown), cost(NetworkCost.Metered)), events)
        port.close()
    }

    @Test
    fun stopAndCloseUnregisterAndFenceNativeCallbacksAcrossRestart() {
        activate(wifi, 1, unmetered = true)
        port.start()
        val stale = native.networkCallbacks.single()
        port.stop()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        port.start()
        stale.onLost(wifi)
        stale.onAvailable(mobile)
        stale.onCapabilitiesChanged(mobile, capabilities(unmetered = false))
        assertEquals(listOf(cost(NetworkCost.Unmetered), cost(NetworkCost.Unmetered)), events)
        val current = native.networkCallbacks.single()
        port.close()
        current.onLost(wifi)
        assertEquals(listOf(cost(NetworkCost.Unmetered), cost(NetworkCost.Unmetered)), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun aMissingServiceDeclinesWithoutReportingAnUnmeteredNetwork() {
        val unavailable =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? =
                    if (name ==
                        Context.CONNECTIVITY_SERVICE
                    ) {
                        null
                    } else {
                        super.getSystemService(name)
                    }
            }
        val monitor = AndroidNetworkCostPort(unavailable, events::add)
        assertEquals(NetworkCost.Unknown, monitor.currentCost())
        assertEquals(false, monitor.start())
        assertEquals(listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), cost(NetworkCost.Unknown)), events)
        monitor.close()
    }

    @Test
    fun nativeServiceAccessFailuresNeverExposeExceptionText() {
        val denied =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.CONNECTIVITY_SERVICE) throw SecurityException("private/path secret")
                    return super.getSystemService(name)
                }
            }
        val monitor = AndroidNetworkCostPort(denied, events::add)
        assertEquals(NetworkCost.Unknown, monitor.currentCost())
        assertEquals(false, monitor.start())
        assertEquals(listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), cost(NetworkCost.Unknown)), events)
        monitor.close()
    }
}
