// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import android.os.Handler
import android.os.Looper
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidBleGattScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : BleGattScheduler {
    override fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable {
        require(delayMillis in 0..4294967295L) { "invalid GATT retry delay" }
        val cancelled = AtomicBoolean()
        val task = Runnable { if (!cancelled.get()) action() }
        if (!handler.postDelayed(task, delayMillis)) throw RejectedExecutionException("ble_scheduler_unavailable")
        return AutoCloseable {
            if (cancelled.compareAndSet(false, true)) handler.removeCallbacks(task)
        }
    }
}
