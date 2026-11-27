// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import org.robolectric.shadows.ShadowNetworkCapabilities

// Feature: contact_recovery.feature @device-link
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [LocalAddressConnectivity::class])
class LocalAddressNativeFailureTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager) as LocalAddressConnectivity
    private val events = mutableListOf<Event>()
    private val ports = mutableListOf<AndroidLocalAddressPort>()
    private val wifi = ShadowNetwork.newInstance(1)

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @After
    fun releaseNativeResources() {
        native.unregistrationFailure = null
        ports.forEach(AndroidLocalAddressPort::close)
        native.networkCallbacks.toList().forEach(manager::unregisterNetworkCallback)
    }

    private fun port(
        context: Context = this.context,
        onEvent: (Event) -> Unit = { events.add(it) },
    ) = AndroidLocalAddressPort(context, onEvent).also(ports::add)

    @Test
    @Config(sdk = [35])
    fun nativeRequestAllowsWifiAndEthernetWithoutInternetAndExcludesCellularAndVpn() {
        val owner = port()
        assertEquals(true, owner.start())
        val transports =
            listOf(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.TRANSPORT_ETHERNET,
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_VPN,
            )
        val matches =
            transports.map { transport ->
                val capabilities = ShadowNetworkCapabilities.newInstance()
                shadowOf(capabilities).addTransportType(transport)
                // Match evolving Android defaults; Internet remains explicitly absent (#773).
                native.request.capabilities.forEach { shadowOf(capabilities).addCapability(it) }
                native.request.canBeSatisfiedBy(capabilities)
            }
        assertEquals(listOf(true, true, false, false), matches)
        assertEquals(false, native.request.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null)), events)
    }

    @Test
    fun partiallyRegisteredFailureRetiresTheCallbackAndCanRecoverAfterNativeRepair() {
        val owner = port()
        native.registrationFailure = SecurityException("secret native path")
        assertEquals(false, owner.start())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(
            listOf(Event.HardwareError("local_address_start_failed", "local_address"), Event.LocalNetworkAddressChanged(null)),
            events,
        )
        native.registrationFailure = null
        assertEquals(true, owner.start())
        assertEquals(1, native.networkCallbacks.size)
        assertEquals(Event.LocalNetworkAddressChanged(null), events.last())
    }

    @Test
    fun reentrantClosureBeforeRegistrationReturnsRetiresItsLateLease() {
        lateinit var owner: AndroidLocalAddressPort
        owner =
            port { event ->
                events.add(event)
                owner.close()
            }
        native.onRegister = { callback ->
            callback.onAvailable(wifi)
            callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.3.4/24"))
        }
        assertEquals(false, owner.start())
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null)), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun failedNativeStopFencesBothCallbacksAndFutureRegistration() {
        val owner = port()
        owner.start()
        val callback = native.networkCallbacks.single()
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.3.4/24"))
        native.unregistrationFailure = SecurityException("secret native path")
        owner.stop()
        callback.onLost(wifi)
        native.unregistrationFailure = null
        assertEquals(false, owner.start())
        assertEquals(
            listOf(
                Event.LocalNetworkAddressChanged(null),
                Event.LocalNetworkAddressChanged("192.168.3.4"),
                Event.HardwareError("local_address_stop_failed", "local_address"),
            ),
            events,
        )
        assertEquals(1, native.networkCallbacks.size)
    }

    @Test
    fun failedCleanupAfterPartialRegistrationPreventsAccumulatingNativeSubscriptions() {
        val owner = port()
        native.registrationFailure = SecurityException("secret register path")
        native.unregistrationFailure = SecurityException("secret unregister path")
        assertEquals(false, owner.start())
        val callback = native.networkCallbacks.single()
        native.registrationFailure = null
        native.unregistrationFailure = null
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.4.5/24"))
        assertEquals(false, owner.start())
        assertEquals(1, native.networkCallbacks.size)
        assertEquals(
            listOf(Event.HardwareError("local_address_start_failed", "local_address"), Event.LocalNetworkAddressChanged(null)),
            events,
        )
    }

    @Test
    fun explicitClosureFromFailedCleanupErrorFencesThePendingUnknownObservation() {
        lateinit var owner: AndroidLocalAddressPort
        owner =
            port { event ->
                events.add(event)
                if (event is Event.HardwareError) owner.close()
            }
        native.registrationFailure = SecurityException("secret register path")
        native.unregistrationFailure = SecurityException("secret unregister path")
        assertEquals(false, owner.start())
        val callback = native.networkCallbacks.single()
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.4.5/24"))
        assertEquals(listOf(Event.HardwareError("local_address_start_failed", "local_address")), events)
        assertEquals(false, owner.start())
    }

    @Test
    fun anErrorCallbackCanRestartWithoutAnOldFailureClearingTheNewAddress() {
        lateinit var owner: AndroidLocalAddressPort
        owner =
            port { event ->
                events.add(event)
                if (event is Event.HardwareError) {
                    native.registrationFailure = null
                    native.onRegister = { callback ->
                        callback.onAvailable(wifi)
                        callback.onLinkPropertiesChanged(wifi, localAddressLinks("10.3.4.5/8"))
                    }
                    owner.start()
                }
            }
        native.registrationFailure = SecurityException("secret native path")
        assertEquals(false, owner.start())
        assertEquals(
            listOf(
                Event.HardwareError("local_address_start_failed", "local_address"),
                Event.LocalNetworkAddressChanged(null),
                Event.LocalNetworkAddressChanged("10.3.4.5"),
            ),
            events,
        )
        assertEquals(1, native.networkCallbacks.size)
    }

    @Test
    fun deniedNativeServiceAccessReportsOnlyFixedErrorsAndUnknown() {
        val denied =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.CONNECTIVITY_SERVICE) throw SecurityException("secret native path")
                    return super.getSystemService(name)
                }
            }
        assertEquals(false, port(denied).start())
        assertEquals(
            listOf(Event.HardwareError("local_address_start_failed", "local_address"), Event.LocalNetworkAddressChanged(null)),
            events,
        )
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }
}
