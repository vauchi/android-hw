// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.wakeup

import android.os.Looper
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidWakeupNativeTest {
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()
    private val port = AndroidWakeupPort(events::add)

    private fun schedule(delay: UInt) = Command.ScheduleWakeup(100u, delay, null, 99u, 88u)

    @Test
    fun handlerReportsThePreparedSubsecondWakeup() {
        assertEquals(true, port.execute(schedule(37u)))
        main.idleFor(Duration.ofMillis(36))
        assertEquals(emptyList<Event>(), events)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(Event.WakeupFired), events)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(Event.WakeupFired), events)
        port.close()
    }

    @Test
    fun handlerCoalescesTheEarlierRequest() {
        port.execute(schedule(100u))
        main.idleFor(Duration.ofMillis(10))
        port.execute(schedule(20u))
        main.idleFor(Duration.ofMillis(19))
        assertEquals(emptyList<Event>(), events)
        main.idleFor(Duration.ofMillis(1))
        assertEquals(listOf(Event.WakeupFired), events)
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(Event.WakeupFired), events)
        port.close()
    }

    @Test
    fun closingThePortRemovesNativeWork() {
        port.execute(schedule(20u))
        port.close()
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(emptyList<Event>(), events)
        assertEquals(false, port.execute(schedule(0u)))
    }
}
