// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

// Feature: contact_exchange.feature @exchange — bounded native callback scheduling.
class NativeCallbackQueueTest {
    private val scheduled = ArrayDeque<Runnable>()
    private val ran = mutableListOf<String>()
    private val failures = mutableListOf<NativeCallbackFailure>()

    private fun queue(
        events: Int = 4,
        bytes: Int = 16,
        executor: Executor = Executor(scheduled::addLast),
    ) = NativeCallbackQueue(executor, events, bytes, failures::add)

    private fun drain() {
        while (scheduled.isNotEmpty()) scheduled.removeFirst().run()
    }

    @Test
    fun oneScheduledWorkerPreservesFifoIncludingReentrantAdmission() {
        val queue = queue()
        assertEquals(
            NativeCallbackAdmission.Accepted,
            queue.offer(1) {
                ran.add("a")
                assertEquals(NativeCallbackAdmission.Accepted, queue.offer(1) { ran.add("b") })
            },
        )
        assertEquals(NativeCallbackAdmission.Accepted, queue.offer(1) { ran.add("c") })
        assertEquals(1, scheduled.size)
        drain()
        assertEquals(listOf("a", "c", "b"), ran)
        assertEquals(emptyList<NativeCallbackFailure>(), failures)
    }

    @Test
    fun countExhaustionReplacesPendingWorkWithOneExplicitFailure() {
        val queue = queue(events = 2)
        queue.offer(1) { ran.add("a") }
        queue.offer(1) { ran.add("b") }
        assertEquals(NativeCallbackAdmission.Overflow, queue.offer(1) { ran.add("c") })
        assertEquals(NativeCallbackAdmission.Closed, queue.offer(1) { ran.add("d") })
        assertEquals(1, scheduled.size)
        drain()
        assertEquals(emptyList<String>(), ran)
        assertEquals(listOf(NativeCallbackFailure.Capacity), failures)
    }

    @Test
    fun byteExhaustionIncludesTheCurrentlyExecutingCallback() {
        val queue = queue(bytes = 4)
        queue.offer(4) {
            ran.add("a")
            assertEquals(NativeCallbackAdmission.Overflow, queue.offer(1) { ran.add("b") })
        }
        drain()
        assertEquals(listOf("a"), ran)
        assertEquals(listOf(NativeCallbackFailure.Capacity), failures)
    }

    @Test
    fun closePurgesQueuedActionsAndRefusesFutureAdmission() {
        val queue = queue()
        queue.offer(1) {
            ran.add("a")
            queue.close()
        }
        queue.offer(1) { ran.add("b") }
        drain()
        assertEquals(listOf("a"), ran)
        assertEquals(NativeCallbackAdmission.Closed, queue.offer(1) { ran.add("c") })
        assertEquals(emptyList<NativeCallbackFailure>(), failures)
    }

    @Test
    fun aRejectedExecutorReturnsAConcreteFailureAndClosesTheQueue() {
        val queue = queue(executor = Executor { throw RejectedExecutionException("private scheduler state") })
        assertEquals(NativeCallbackAdmission.ExecutorUnavailable, queue.offer(1) { ran.add("a") })
        assertEquals(NativeCallbackAdmission.Closed, queue.offer(1) { ran.add("b") })
        assertEquals(emptyList<String>(), ran)
        assertEquals(emptyList<NativeCallbackFailure>(), failures)
    }

    @Test
    fun callbackExceptionsAbortRemainingWorkWithoutExposingTheirText() {
        val queue = queue()
        queue.offer(1) { error("private native state") }
        queue.offer(1) { ran.add("b") }
        drain()
        assertEquals(emptyList<String>(), ran)
        assertEquals(listOf(NativeCallbackFailure.Callback), failures)
        assertEquals(NativeCallbackAdmission.Closed, queue.offer(1) { ran.add("c") })
    }

    @Test
    fun malformedOrOversizedCostsCannotWrapTheByteBudget() {
        for (size in listOf(-1, 17, Int.MAX_VALUE)) {
            val queue = queue()
            assertEquals(NativeCallbackAdmission.Overflow, queue.offer(size) { ran.add("unsafe") })
            drain()
        }
        assertEquals(emptyList<String>(), ran)
        assertEquals(List(3) { NativeCallbackFailure.Capacity }, failures)
    }

    @Test
    fun anInlineExecutorCanDrainWithoutHoldingTheAdmissionLock() {
        val queue = queue(executor = Executor(Runnable::run))
        assertEquals(NativeCallbackAdmission.Accepted, queue.offer(2) { ran.add("a") })
        assertEquals(listOf("a"), ran)
        assertEquals(emptyList<NativeCallbackFailure>(), failures)
    }

    @Test
    fun randomizedAdmissionDrainAndClosePreserveFifoAndTheResourceBudgets() =
        runBlocking<Unit> {
            checkAll(250, Arb.list(Arb.int(0..31), 1..80)) { history ->
                val tasks = ArrayDeque<Runnable>()
                val delivered = mutableListOf<Int>()
                val errors = mutableListOf<NativeCallbackFailure>()
                val queue = NativeCallbackQueue(Executor(tasks::addLast), 4, 16, errors::add)
                val pending = mutableListOf<Pair<Int, Int>>()
                val expected = mutableListOf<Int>()
                val expectedErrors = mutableListOf<NativeCallbackFailure>()
                var stopped = false
                var faultPending = false
                for ((index, operation) in history.withIndex()) {
                    when (operation) {
                        0 -> {
                            queue.close()
                            pending.clear()
                            faultPending = false
                            stopped = true
                        }

                        1 -> {
                            if (faultPending) {
                                expectedErrors.add(NativeCallbackFailure.Capacity)
                                faultPending = false
                            }
                            expected.addAll(pending.map { it.first })
                            pending.clear()
                            while (tasks.isNotEmpty()) tasks.removeFirst().run()
                            assertEquals(expected, delivered)
                            assertEquals(expectedErrors, errors)
                        }

                        else -> {
                            val cost = operation % 9
                            val result = queue.offer(cost) { delivered.add(index) }
                            when {
                                stopped -> {
                                    assertEquals(NativeCallbackAdmission.Closed, result)
                                }

                                pending.size == 4 || pending.sumOf { it.second } + cost > 16 -> {
                                    assertEquals(NativeCallbackAdmission.Overflow, result)
                                    pending.clear()
                                    stopped = true
                                    faultPending = true
                                }

                                else -> {
                                    assertEquals(NativeCallbackAdmission.Accepted, result)
                                    pending.add(index to cost)
                                }
                            }
                        }
                    }
                    assertTrue("only one drain may be scheduled", tasks.size <= 1)
                }
                queue.close()
                while (tasks.isNotEmpty()) tasks.removeFirst().run()
                assertEquals(expected, delivered)
                assertEquals(expectedErrors, errors)
            }
        }
}
