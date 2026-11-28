// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.util.concurrent.atomic.AtomicReference

/** Only terminal native acknowledgments release a reservation; a stop request does not. */
internal class DirectNsdSlot {
    private val current = AtomicReference<Ticket?>()

    class Ticket internal constructor(
        private val slot: DirectNsdSlot,
    ) {
        fun isCurrent(): Boolean = slot.current.get() === this

        fun finish(): Boolean = slot.current.compareAndSet(this, null)
    }

    fun acquire(): Ticket? = Ticket(this).takeIf { current.compareAndSet(null, it) }
}

internal class DirectNsdSlots {
    val discovery = DirectNsdSlot()
    val registration = DirectNsdSlot()
    val resolution = DirectNsdSlot()

    companion object {
        val process = DirectNsdSlots()
    }
}
