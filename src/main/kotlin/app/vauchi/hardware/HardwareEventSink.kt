// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event

/** Invoke [event] under the host's command/admission lock; null fences a stale callback. */
internal fun interface HardwareEventSink {
    fun publish(event: () -> Event?): DeliveryError?
}
