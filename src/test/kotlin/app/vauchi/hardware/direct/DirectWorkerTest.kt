// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import org.junit.Assert.*
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// Feature: contact_exchange.feature @exchange — bounded native direct work admission.
class DirectWorkerTest {
    private fun CountDownLatch.awaitResult() = assertTrue("worker did not reach its boundary", await(2, TimeUnit.SECONDS))

    @Test fun aBlockedWorkerAllowsOnlyOnePendingExchange() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val second = CountDownLatch(1)
            val blocked =
                DirectWorkerTask {
                    started.countDown()
                    release.await()
                }
            val pending = DirectWorkerTask { second.countDown() }
            val excess = DirectWorkerTask { fail("capacity exceeded") }
            val firstLease = worker.submit(WeakReference(blocked))
            try {
                assertNotNull(firstLease)
                started.awaitResult()
                assertNotNull(worker.submit(WeakReference(pending)))
                assertNull(worker.submit(WeakReference(excess)))
                assertEquals(1L, second.count)
            } finally {
                release.countDown()
            }
            second.awaitResult()
        }
    }

    @Test fun cancellingQueuedWorkFreesItsExactCapacityWithoutRunningIt() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val replacementDone = CountDownLatch(1)
            val cancelledRan = AtomicBoolean()
            val blocked =
                DirectWorkerTask {
                    started.countDown()
                    release.await()
                }
            val cancelled = DirectWorkerTask { cancelledRan.set(true) }
            val replacement = DirectWorkerTask { replacementDone.countDown() }
            worker.submit(WeakReference(blocked))
            try {
                started.awaitResult()
                val old = requireNotNull(worker.submit(WeakReference(cancelled)))
                old.close()
                old.close()
                assertNotNull(worker.submit(WeakReference(replacement)))
            } finally {
                release.countDown()
            }
            replacementDone.awaitResult()
            assertFalse(cancelledRan.get())
        }
    }

    @Test fun cancellationInterruptsTheActiveNativeTaskAndAllowsTheNextTask() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val next = CountDownLatch(1)
            val blocked =
                DirectWorkerTask {
                    started.countDown()
                    try {
                        CountDownLatch(1).await()
                    } catch (_: InterruptedException) {
                        interrupted.countDown()
                    }
                }
            val pending = DirectWorkerTask { next.countDown() }
            val first = requireNotNull(worker.submit(WeakReference(blocked)))
            started.awaitResult()
            assertNotNull(worker.submit(WeakReference(pending)))
            first.close()
            interrupted.awaitResult()
            next.awaitResult()
        }
    }

    @Test fun aClearedQueuedOwnerIsSkippedWithoutEnteringTheTask() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val observed = CountDownLatch(1)
            val blocked =
                DirectWorkerTask {
                    started.countDown()
                    release.await()
                }
            val dropped = DirectWorkerTask { fail("cleared owner was retained") }
            val obtained = AtomicReference<DirectWorkerTask?>(dropped)
            val weak =
                object : WeakReference<DirectWorkerTask>(dropped) {
                    override fun get(): DirectWorkerTask? =
                        super.get().also {
                            obtained.set(it)
                            observed.countDown()
                        }
                }
            worker.submit(WeakReference(blocked))
            try {
                started.awaitResult()
                assertNotNull(worker.submit(weak))
                weak.clear()
            } finally {
                release.countDown()
            }
            observed.awaitResult()
            assertNull(obtained.get())
        }
    }

    @Test fun aFailedNativeTaskDoesNotTerminateWorkerAdmission() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val next = CountDownLatch(1)
            val failing =
                DirectWorkerTask {
                    started.countDown()
                    release.await()
                    error("private native state")
                }
            val pending = DirectWorkerTask { next.countDown() }
            worker.submit(WeakReference(failing))
            try {
                started.awaitResult()
                assertNotNull(worker.submit(WeakReference(pending)))
            } finally {
                release.countDown()
            }
            next.awaitResult()
        }
    }

    @Test fun shutdownRejectsNewNativeWork() {
        val worker = DirectWorker()
        worker.close()
        val task = DirectWorkerTask { fail("closed worker ran") }
        assertNull(worker.submit(WeakReference(task)))
    }

    @Test fun cancelledWorkIgnoringInterruptionCannotSpawnAReplacementThread() {
        DirectWorker().use { worker ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val next = CountDownLatch(1)
            val blocked =
                DirectWorkerTask {
                    started.countDown()
                    while (release.count != 0L) {
                        try {
                            release.await()
                        } catch (_: InterruptedException) {
                            interrupted.countDown()
                        }
                    }
                }
            val pending = DirectWorkerTask { next.countDown() }
            val excess = DirectWorkerTask { next.countDown() }
            val first = requireNotNull(worker.submit(WeakReference(blocked)))
            try {
                started.awaitResult()
                first.close()
                interrupted.awaitResult()
                assertNotNull(worker.submit(WeakReference(pending)))
                assertNull(worker.submit(WeakReference(excess)))
                assertEquals(1L, next.count)
            } finally {
                release.countDown()
            }
            next.awaitResult()
        }
    }
}
