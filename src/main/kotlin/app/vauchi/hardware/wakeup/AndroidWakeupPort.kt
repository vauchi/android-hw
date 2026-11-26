// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.wakeup

import app.vauchi.contract.Command
import app.vauchi.contract.Event

class AndroidWakeupPort internal constructor(
    private val scheduler: WakeupScheduler,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    constructor(onEvent: (Event) -> Unit) : this(MainLooperWakeupScheduler(), onEvent)

    private val guard = Any()
    private var closed = false
    private var pending: Alarm? = null

    /** Core owns cadence; one earlier pending wake coalesces later requests (ADR-044 Am2a). */
    fun execute(command: Command): Boolean =
        synchronized(guard) {
            if (closed || command !is Command.ScheduleWakeup) return false
            val delay = command.delayMillis.toLong()
            val due =
                try {
                    scheduler.nowMillis() + delay
                } catch (_: Exception) {
                    onEvent(Event.HardwareError("wakeup_schedule_failed", "timer"))
                    return true
                }
            val previous = pending
            if (previous != null && previous.due <= due) return true
            pending = null
            if (previous != null) {
                try {
                    scheduler.cancel(previous)
                } catch (_: Exception) {
                    // Refuse more acquisition when native ownership cannot be released (#773).
                    closed = true
                    onEvent(Event.HardwareError("wakeup_cancel_failed", "timer"))
                    return true
                }
            }
            val alarm = Alarm(due)
            pending = alarm
            val accepted =
                try {
                    scheduler.post(delay, alarm)
                } catch (_: Exception) {
                    pending = null
                    onEvent(Event.HardwareError("wakeup_schedule_failed", "timer"))
                    return true
                }
            if (!accepted) {
                pending = null
                onEvent(Event.HardwareUnavailable("timer"))
            }
            true
        }

    override fun close() {
        synchronized(guard) {
            if (closed) return
            closed = true
            val previous = pending
            pending = null
            if (previous != null) {
                try {
                    scheduler.cancel(previous)
                } catch (_: Exception) {
                    // Callback identity is already invalidated if native cleanup fails (#773).
                }
            }
        }
    }

    private inner class Alarm(
        val due: Long,
    ) : Runnable {
        override fun run() {
            synchronized(guard) {
                if (closed || pending !== this) return
                pending = null
                onEvent(Event.WakeupFired)
            }
        }
    }
}
