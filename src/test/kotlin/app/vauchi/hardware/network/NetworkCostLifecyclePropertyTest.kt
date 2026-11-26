// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkCostLifecyclePropertyTest {
    private enum class Action { Start, Stop, Close, Read, Unknown, Metered, Unmetered, ReplayFirst }

    @Test
    fun randomLifecycleProgramsPreserveSubscriptionAndEventOwnership() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.enum<Action>(), 1..100)) { program ->
                val device = NetworkCostDevice()
                val observed = mutableListOf<Event>()
                val expected = mutableListOf<Event>()
                val port = AndroidNetworkCostPort(device, observed::add)
                var closed = false
                var activeIndex: Int? = null
                var last: NetworkCost? = null

                fun receive(value: NetworkCost) {
                    if (activeIndex != null && !closed && value != last) {
                        expected.add(Event.NetworkCostChanged(value))
                        last = value
                    }
                }

                for (action in program) {
                    when (action) {
                        Action.Start -> {
                            val wasActive = activeIndex != null
                            assertEquals(!closed, port.start())
                            if (!closed && !wasActive) {
                                activeIndex = device.callbacks.lastIndex
                                last = null
                                receive(NetworkCost.Metered)
                            }
                        }

                        Action.Stop -> {
                            port.stop()
                            activeIndex = null
                        }

                        Action.Close -> {
                            port.close()
                            activeIndex = null
                            closed = true
                        }

                        Action.Read -> {
                            assertEquals(if (closed) NetworkCost.Unknown else NetworkCost.Metered, port.currentCost())
                        }

                        Action.ReplayFirst -> {
                            device.callbacks.firstOrNull()?.invoke(NetworkCost.Unknown)
                            if (activeIndex == 0) receive(NetworkCost.Unknown)
                        }

                        else -> {
                            val value =
                                when (action) {
                                    Action.Metered -> NetworkCost.Metered
                                    Action.Unmetered -> NetworkCost.Unmetered
                                    else -> NetworkCost.Unknown
                                }
                            device.callbacks.lastOrNull()?.invoke(value)
                            receive(value)
                        }
                    }
                    assertEquals(expected, observed)
                    assertEquals(if (activeIndex != null) 1 else 0, device.subscriptions)
                }
                port.close()
                assertEquals(0, device.subscriptions)
                assertEquals(expected, observed)
            }
        }
}
