// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

// Feature: contact_recovery.feature @device-link
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidLocalAddressTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val events = mutableListOf<Event>()
    private val port = AndroidLocalAddressPort(context, events::add)
    private val wifi = ShadowNetwork.newInstance(41)
    private val ethernet = ShadowNetwork.newInstance(42)

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @After
    fun closeOwner() = port.close()

    private fun properties(vararg addresses: String) = localAddressLinks(*addresses)

    private fun address(value: String?) = Event.LocalNetworkAddressChanged(value)

    @Test
    fun nativeLinkChangesPublishOnlyPrivateIpv4AndRetireLostAddresses() {
        assertEquals(true, port.start())
        assertEquals(true, port.start())
        assertEquals(listOf(address(null)), events)
        val callback = native.networkCallbacks.single()
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, properties("127.0.0.1/8", "169.254.2.3/16", "8.8.8.8/24", "fd00::1/64", "192.168.5.7/24"))
        callback.onLinkPropertiesChanged(wifi, properties("192.168.5.7/24"))
        callback.onLinkPropertiesChanged(wifi, properties("10.2.3.4/8"))
        callback.onLost(wifi)
        assertEquals(listOf(address(null), address("192.168.5.7"), address("10.2.3.4"), address(null)), events)
        assertEquals(1, native.networkCallbacks.size)
        port.close()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun unrelatedNetworkLossPreservesTheCurrentAddressAndCurrentLossFallsBack() {
        port.start()
        val callback = native.networkCallbacks.single()
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, properties("192.168.1.2/24"))
        callback.onAvailable(ethernet)
        callback.onLinkPropertiesChanged(ethernet, properties("10.1.2.3/8"))
        callback.onLost(ethernet)
        assertEquals(listOf(address(null), address("192.168.1.2")), events)
        callback.onAvailable(ethernet)
        callback.onLinkPropertiesChanged(ethernet, properties("10.1.2.3/8"))
        callback.onLost(wifi)
        assertEquals(listOf(address(null), address("192.168.1.2"), address("10.1.2.3")), events)
    }

    @Test
    fun stopAndRestartFencePriorCallbacksWithoutReusingTheirAddress() {
        port.start()
        val stale = native.networkCallbacks.single()
        stale.onAvailable(wifi)
        stale.onLinkPropertiesChanged(wifi, properties("192.168.1.2/24"))
        port.stop()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(true, port.start())
        stale.onLinkPropertiesChanged(wifi, properties("10.0.0.9/8"))
        stale.onLost(wifi)
        val current = native.networkCallbacks.single()
        current.onAvailable(ethernet)
        current.onLinkPropertiesChanged(ethernet, properties("172.16.4.5/16"))
        port.close()
        current.onLost(ethernet)
        assertEquals(false, port.start())
        assertEquals(listOf(address(null), address("192.168.1.2"), address(null), address("172.16.4.5")), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }
}
