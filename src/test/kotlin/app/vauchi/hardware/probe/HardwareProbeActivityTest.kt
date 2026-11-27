// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.probe

import android.os.Looper
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

// Feature: contact_exchange.feature @exchange
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
@LooperMode(LooperMode.Mode.PAUSED)
class HardwareProbeActivityTest {
    private val main = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<ActivityController<HardwareProbeActivity>>()

    private fun launch(): ActivityController<HardwareProbeActivity> =
        Robolectric.buildActivity(HardwareProbeActivity::class.java).setup().also(controllers::add)

    private fun wake(delay: UInt) = Command.ScheduleWakeup(0u, delay, 0u, 0u, 0u)

    @After
    fun closeHosts() {
        controllers.filterNot { it.get().isDestroyed }.forEach { it.pause().stop().destroy() }
        main.idle()
    }

    @Test
    fun commandDrivenHostDeliversTheProductionExecutorsNativeWakeup() {
        val host = launch().get()
        assertTrue(host.execute(wake(103u)))
        main.idleFor(Duration.ofMillis(102))
        assertNull(host.pollObservation())
        main.idleFor(Duration.ofMillis(1))
        assertEquals(Event.WakeupFired, host.pollObservation())
        main.idleFor(Duration.ofSeconds(1))
        assertNull(host.pollObservation())
    }

    @Test
    fun destructionCancelsPendingCommandsAndFencesTheHost() {
        val controller = launch()
        val host = controller.get()
        assertTrue(host.execute(wake(103u)))
        controller.pause().stop().destroy()
        main.idleFor(Duration.ofMillis(103))
        assertNull(host.pollObservation())
        assertFalse(host.execute(wake(0u)))
    }

    @Test
    fun aFullProbeRecorderRejectsFurtherObservationsAndClosesNativeExecution() {
        val host = launch().get()
        assertTrue(host.execute(wake(0u)))
        main.idle()
        assertTrue(host.execute(wake(0u)))
        main.idle()
        assertFalse(host.execute(wake(0u)))
        assertEquals(Event.WakeupFired, host.pollObservation())
        assertNull(host.pollObservation())
    }

    @Test
    fun blockingObservationRequiresAnInstrumentationThreadAndBoundedTimeout() {
        val host = launch().get()
        assertEquals(
            "Wait on the instrumentation thread",
            assertThrows(IllegalStateException::class.java) { host.awaitObservation(1000) }.message,
        )
        assertEquals(
            "Timeout must be 1..5000 ms",
            assertThrows(IllegalArgumentException::class.java) { host.awaitObservation(0) }.message,
        )
    }
}
