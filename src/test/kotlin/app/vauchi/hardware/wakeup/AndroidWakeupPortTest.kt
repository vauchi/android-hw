// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.wakeup

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AndroidWakeupPortTest {
    private val scheduler = ManualWakeupScheduler()
    private val events = mutableListOf<Event>()
    private val port = AndroidWakeupPort(scheduler, events::add)

    private fun schedule(delay: UInt) = Command.ScheduleWakeup(999u, delay, 777u, 888u, 666u)

    @Test
    fun preparedDelayProducesOneTypedWakeupWithoutDerivingAnInterval() {
        assertEquals(true, port.execute(schedule(25u)))
        scheduler.advance(24)
        assertEquals(emptyList<Event>(), events)
        scheduler.advance(1)
        assertEquals(listOf(Event.WakeupFired), events)
        scheduler.advance(10_000)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun allUnsignedDelaysRetainTheirMilliseconds() =
        runBlocking<Unit> {
            checkAll(100, Arb.long(1..UInt.MAX_VALUE.toLong())) { delay ->
                val clock = ManualWakeupScheduler()
                val observed = mutableListOf<Event>()
                val timer = AndroidWakeupPort(clock, observed::add)
                assertEquals(true, timer.execute(schedule(delay.toUInt())))
                clock.advance(delay - 1)
                assertEquals(emptyList<Event>(), observed)
                clock.advance(1)
                assertEquals(listOf(Event.WakeupFired), observed)
                timer.close()
            }
        }

    @Test
    fun aShorterRequestAdvancesThePendingWakeup() {
        port.execute(schedule(10_000u))
        scheduler.advance(100)
        port.execute(schedule(50u))
        scheduler.advance(49)
        assertEquals(emptyList<Event>(), events)
        scheduler.advance(1)
        assertEquals(listOf(Event.WakeupFired), events)
        scheduler.advance(10_000)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun laterRequestsDoNotPostponeAnAlreadyEarlierWakeup() {
        port.execute(schedule(500u))
        scheduler.advance(100)
        port.execute(schedule(1_000u))
        scheduler.advance(399)
        assertEquals(emptyList<Event>(), events)
        scheduler.advance(1)
        assertEquals(listOf(Event.WakeupFired), events)
        scheduler.advance(2_000)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun zeroDelayStillRunsThroughTheNativeQueue() {
        assertEquals(true, port.execute(schedule(0u)))
        assertEquals(emptyList<Event>(), events)
        scheduler.advance(0)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun unrelatedCommandsLeaveThePendingWakeupAlone() {
        port.execute(schedule(30u))
        assertEquals(false, port.execute(Command.AccelerometerStart))
        scheduler.advance(30)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun closeFencesQueuedCallbacksAndRejectsFurtherScheduling() {
        port.execute(schedule(30u))
        val stale = scheduler.callbacks.single()
        port.close()
        port.close()
        stale.run()
        scheduler.advance(30)
        assertEquals(false, port.execute(schedule(0u)))
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun anOldCancelledCallbackCannotAnswerItsReplacement() {
        port.execute(schedule(100u))
        val stale = scheduler.callbacks.single()
        port.execute(schedule(10u))
        stale.run()
        assertEquals(emptyList<Event>(), events)
        scheduler.advance(10)
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun duplicateNativeCallbacksProduceOnlyOneEvent() {
        port.execute(schedule(0u))
        val callback = scheduler.callbacks.single()
        callback.run()
        callback.run()
        assertEquals(listOf(Event.WakeupFired), events)
    }

    @Test
    fun eventDeliveryCanScheduleTheNextCorePreparedWakeup() {
        lateinit var timer: AndroidWakeupPort
        timer =
            AndroidWakeupPort(scheduler) { event ->
                events.add(event)
                if (events.size == 1) timer.execute(schedule(10u))
            }
        timer.execute(schedule(5u))
        scheduler.advance(14)
        assertEquals(listOf(Event.WakeupFired), events)
        scheduler.advance(1)
        assertEquals(listOf(Event.WakeupFired, Event.WakeupFired), events)
        timer.close()
    }

    @Test
    fun aRejectedNativeQueueReportsUnavailableAndAllowsRecovery() {
        scheduler.accepts = false
        assertEquals(true, port.execute(schedule(10u)))
        assertEquals(listOf(Event.HardwareUnavailable("timer")), events)
        scheduler.accepts = true
        port.execute(schedule(5u))
        scheduler.advance(5)
        assertEquals(listOf(Event.HardwareUnavailable("timer"), Event.WakeupFired), events)
    }

    @Test
    fun aNativeSchedulingFailureDoesNotExposeItsMessage() {
        scheduler.postFailure = SecurityException("private/path secret")
        assertEquals(true, port.execute(schedule(10u)))
        assertEquals(listOf(Event.HardwareError("wakeup_schedule_failed", "timer")), events)
        scheduler.postFailure = null
        port.execute(schedule(2u))
        scheduler.advance(2)
        assertEquals(listOf(Event.HardwareError("wakeup_schedule_failed", "timer"), Event.WakeupFired), events)
    }

    @Test
    fun failedCancellationFencesTheOldCallbackAndStopsFurtherAcquisition() {
        port.execute(schedule(100u))
        val stale = scheduler.callbacks.single()
        scheduler.cancelFailure = SecurityException("private/path secret")
        assertEquals(true, port.execute(schedule(10u)))
        stale.run()
        scheduler.advance(100)
        assertEquals(listOf(Event.HardwareError("wakeup_cancel_failed", "timer")), events)
        assertEquals(false, port.execute(schedule(1u)))
    }

    @Test
    fun failedCloseCleanupStillFencesLateCallbacks() {
        port.execute(schedule(100u))
        scheduler.cancelFailure = SecurityException("private/path secret")
        port.close()
        scheduler.advance(100)
        assertEquals(emptyList<Event>(), events)
        assertEquals(false, port.execute(schedule(1u)))
    }
}
