// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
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
class LocalAddressPropertyTest {
    private enum class Action { Start, Stop, Close, Address, Loss, ReplayFirst }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val wifi = ShadowNetwork.newInstance(8)

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @Test
    fun generatedNativeIpv4FactsPreservePrivateAddressFilteringAndDeduplication() =
        runBlocking<Unit> {
            val events = mutableListOf<Event>()
            AndroidLocalAddressPort(context, events::add).use { port ->
                port.start()
                val callback = native.networkCallbacks.single()
                callback.onAvailable(wifi)
                var previous: String? = null
                checkAll(
                    160,
                    Arb.element(listOf(0, 10, 127, 169, 172, 192, 223, 255)),
                    Arb.int(0..255),
                    Arb.int(0..255),
                    Arb.int(0..255),
                ) { a, b, c, d ->
                    events.clear()
                    val value = "$a.$b.$c.$d"
                    val expected = if (a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)) value else null
                    callback.onLinkPropertiesChanged(wifi, localAddressLinks("$value/24"))
                    assertEquals(if (expected == previous) emptyList() else listOf(Event.LocalNetworkAddressChanged(expected)), events)
                    previous = expected
                }
            }
            assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        }

    @Test
    fun privateIpv4RangesPreserveTheirNativeBoundaryValues() {
        val events = mutableListOf<Event>()
        AndroidLocalAddressPort(context, events::add).use { port ->
            port.start()
            val callback = native.networkCallbacks.single()
            callback.onAvailable(wifi)
            listOf("172.15.0.1", "172.16.0.1", "172.31.0.1", "172.32.0.1", "192.167.0.1", "192.168.0.1", "192.169.0.1")
                .forEach { callback.onLinkPropertiesChanged(wifi, localAddressLinks("$it/24")) }
            assertEquals(listOf(null, "172.16.0.1", "172.31.0.1", null, "192.168.0.1", null).map(Event::LocalNetworkAddressChanged), events)
        }
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun generatedLifecycleProgramsKeepOnlyTheCurrentNativeSubscriptionLive() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.enum<Action>(), 1..80)) { program ->
                val events = mutableListOf<Event>()
                val expected = mutableListOf<Event>()
                val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
                var active: ConnectivityManager.NetworkCallback? = null
                var closed = false
                var last: String? = null
                AndroidLocalAddressPort(context, events::add).use { port ->
                    for (action in program) {
                        when (action) {
                            Action.Start -> {
                                val wasActive = active != null
                                assertEquals(!closed, port.start())
                                if (!closed && !wasActive) {
                                    active = native.networkCallbacks.single().also(callbacks::add)
                                    last = null
                                    expected.add(Event.LocalNetworkAddressChanged(null))
                                }
                            }

                            Action.Stop -> {
                                port.stop()
                                active = null
                                last = null
                            }

                            Action.Close -> {
                                port.close()
                                active = null
                                last = null
                                closed = true
                            }

                            Action.Loss -> {
                                callbacks.lastOrNull()?.onLost(wifi)
                                if (active != null && last != null) expected.add(Event.LocalNetworkAddressChanged(null))
                                last = null
                            }

                            else -> {
                                val callback = if (action == Action.ReplayFirst) callbacks.firstOrNull() else callbacks.lastOrNull()
                                val value = if (action == Action.ReplayFirst) "10.9.8.7" else "192.168.1.2"
                                callback?.onAvailable(wifi)
                                callback?.onLinkPropertiesChanged(wifi, localAddressLinks("$value/24"))
                                if (active != null && callback === active && last != value) {
                                    expected.add(Event.LocalNetworkAddressChanged(value))
                                    last = value
                                }
                            }
                        }
                        assertEquals(expected, events)
                        assertEquals(if (active == null) 0 else 1, native.networkCallbacks.size)
                    }
                }
                assertEquals(expected, events)
                assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
            }
        }
}
