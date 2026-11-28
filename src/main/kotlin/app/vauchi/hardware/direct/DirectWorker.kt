// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun interface DirectWorkerTask {
    fun run()
}

/** Process admission remains bounded even when a canceled native lookup ignores interruption. */
internal class DirectWorker : AutoCloseable {
    private val executor =
        ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(1),
            { runnable -> Thread(runnable, "vauchi-direct-io").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

    fun submit(task: WeakReference<DirectWorkerTask>): AutoCloseable? {
        val future =
            FutureTask {
                task.get()?.run()
                Unit
            }
        return try {
            executor.execute(future)
            AutoCloseable {
                future.cancel(true)
                executor.remove(future)
            }
        } catch (_: RejectedExecutionException) {
            future.cancel(false)
            null
        }
    }

    override fun close() {
        for (pending in executor.shutdownNow()) (pending as? Future<*>)?.cancel(true)
    }

    companion object {
        val process = DirectWorker()
    }
}
