// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.wakeup

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

internal interface WakeupScheduler {
    fun nowMillis(): Long

    fun post(
        delayMillis: Long,
        callback: Runnable,
    ): Boolean

    fun cancel(callback: Runnable)
}

internal class MainLooperWakeupScheduler : WakeupScheduler {
    private val handler = Handler(Looper.getMainLooper())

    override fun nowMillis(): Long = SystemClock.uptimeMillis()

    override fun post(
        delayMillis: Long,
        callback: Runnable,
    ): Boolean = handler.postDelayed(callback, delayMillis)

    override fun cancel(callback: Runnable) = handler.removeCallbacks(callback)
}
