// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

// Feature: contact_exchange.feature @exchange — bounded serialized native central operations.
class BleGattQueueTest {
    private class Clock : BleGattScheduler {
        class Entry(
            val due: Long,
            val action: () -> Unit,
        ) {
            var cancelled = false
        }

        val entries = mutableListOf<Entry>()
        var now = 0L
        var closes = 0
        var closeFails = false
        var onSchedule: (() -> Unit)? = null
        var onCancel: (() -> Unit)? = null

        override fun schedule(
            delayMillis: Long,
            action: () -> Unit,
        ): AutoCloseable {
            val entry = Entry(now + delayMillis, action).also(entries::add)
            onSchedule?.also { onSchedule = null }?.invoke()
            return AutoCloseable {
                closes++
                entry.cancelled = true
                onCancel?.also { onCancel = null }?.invoke()
                if (closeFails) error("private timer state")
            }
        }

        fun advance(millis: Long) {
            val target = now + millis
            while (true) {
                val next = entries.filter { !it.cancelled && it.due <= target }.minByOrNull { it.due } ?: break
                entries.remove(next)
                now = next.due
                next.action()
            }
            now = target
        }
    }

    private val characteristic = UUID.fromString("10111213-1415-1617-1819-1a1b1c1d1e1f")
    private val other = UUID.fromString("20212223-2425-2627-2829-2a2b2c2d2e2f")
    private val descriptor = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val clock = Clock()
    private val calls = mutableListOf<BleGattOperation>()
    private val times = mutableListOf<Long>()
    private val completed = mutableListOf<BleGattOperation>()
    private val values = mutableListOf<ByteArray?>()
    private val failures = mutableListOf<BleGattFailure>()
    private var admission: (BleGattOperation) -> BleGattAdmission = { BleGattAdmission.Accepted }

    private fun retry() = NativeBleRetry(listOf(3), listOf(7, 9), listOf(10, 20), 100)

    private fun queue(
        operations: Int = 16,
        bytes: Int = 1024,
        policy: NativeBleRetry = retry(),
    ) = BleGattQueue(
        policy,
        operations,
        bytes,
        clock,
        { operation ->
            calls.add(operation)
            times.add(clock.now)
            admission(operation)
        },
        { operation, value ->
            completed.add(operation)
            values.add(value)
        },
        failures::add,
    )

    private fun write(value: ByteArray = byteArrayOf(1)) = BleGattOperation.Write(characteristic, value, 2)

    @Test
    fun startsSuspendedAndRunsOneOperationUntilItsMatchingCompletion() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Subscribe(characteristic, descriptor, byteArrayOf(1, 0))))
            assertTrue(it.enqueue(write()))
            assertTrue(it.enqueue(BleGattOperation.Read(characteristic)))
            assertEquals(0, calls.size)
            it.resume()
            it.resume()
            assertEquals(1, calls.size)
            it.descriptorWritten(characteristic, descriptor, true)
            assertEquals(2, calls.size)
            it.written(other, true)
            assertEquals(0, completed.filterIsInstance<BleGattOperation.Write>().size)
            it.written(characteristic, true)
            assertEquals(3, calls.size)
            val data = byteArrayOf(8, 9)
            it.read(characteristic, true, data)
            data.fill(99)
            assertEquals(3, completed.size)
            assertArrayEquals(byteArrayOf(8, 9), values.last())
            assertEquals(emptyList<BleGattFailure>(), failures)
        }
    }

    @Test
    fun queuedWritesAndNativeRetriesOwnTheirBytes() {
        val data = byteArrayOf(4, 5)
        admission = { operation ->
            if (calls.size == 1) {
                (operation as BleGattOperation.Write).data.fill(77)
                BleGattAdmission.Busy
            } else {
                BleGattAdmission.Accepted
            }
        }
        queue().use {
            assertTrue(it.enqueue(write(data)))
            data.fill(99)
            it.resume()
            clock.advance(10)
            assertEquals(2, calls.size)
            assertArrayEquals(byteArrayOf(4, 5), (calls.last() as BleGattOperation.Write).data)
            it.written(characteristic, true)
            assertEquals(1, completed.size)
        }
    }

    @Test
    fun missingAttributesDoNotConsumeTheBusyDelaySequence() {
        val answers =
            ArrayDeque(
                listOf(
                    BleGattAdmission.MissingAttribute,
                    BleGattAdmission.MissingAttribute,
                    BleGattAdmission.Busy,
                    BleGattAdmission.Accepted,
                ),
            )
        admission = { answers.removeFirst() }
        queue().use {
            assertTrue(it.enqueue(write()))
            it.resume()
            clock.advance(7)
            clock.advance(9)
            clock.advance(10)
            assertEquals(listOf(0L, 7L, 16L, 26L), times)
            it.written(characteristic, true)
            assertEquals(1, completed.size)
            assertEquals(emptyList<BleGattFailure>(), failures)
        }
    }

    @Test
    fun acceptedTimeoutNeverDuplicatesAnAmbiguousNativeRequest() {
        queue().use {
            assertTrue(it.enqueue(write()))
            assertTrue(it.enqueue(write(byteArrayOf(2))))
            it.resume()
            clock.advance(100)
            clock.advance(10)
            clock.advance(100)
            clock.advance(20)
            clock.advance(100)
            assertEquals(1, calls.size)
            assertEquals(emptyList<BleGattOperation>(), completed)
            assertEquals(listOf(BleGattFailure.RetryExhausted), failures)
            assertFalse(it.enqueue(write()))
        }
    }

    @Test
    fun lateCompletionCancelsItsBackoffAndCannotAdvanceAnotherWrite() {
        queue().use {
            assertTrue(it.enqueue(write()))
            assertTrue(it.enqueue(write(byteArrayOf(2))))
            it.resume()
            clock.advance(100)
            clock.advance(5)
            it.written(characteristic, true)
            assertEquals(2, calls.size)
            clock.advance(5)
            assertEquals(2, calls.size)
            assertEquals(1, completed.size)
            it.written(characteristic, true)
            clock.advance(1000)
            assertEquals(2, completed.size)
            assertEquals(emptyList<BleGattFailure>(), failures)
        }
    }

    @Test
    fun operationCountIncludesTheNativeRequestInFlight() {
        queue(operations = 2).use {
            assertTrue(it.enqueue(write()))
            it.resume()
            assertTrue(it.enqueue(BleGattOperation.Read(characteristic)))
            assertFalse(it.enqueue(write()))
            assertEquals(listOf(BleGattFailure.Capacity), failures)
            it.written(characteristic, true)
            assertEquals(1, calls.size)
            assertEquals(0, completed.size)
        }
    }

    @Test
    fun ownedBytesIncludeActiveAndQueuedWrites() {
        queue(bytes = 4).use {
            assertTrue(it.enqueue(write(byteArrayOf(1, 2, 3))))
            it.resume()
            assertFalse(it.enqueue(write(byteArrayOf(4, 5))))
            assertEquals(listOf(BleGattFailure.Capacity), failures)
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun wrongCallbackKindDoesNotCompleteAReadAndFailedStatusIsExplicit() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Read(characteristic)))
            it.resume()
            it.written(characteristic, true)
            assertEquals(0, completed.size)
            it.read(characteristic, false, null)
            assertEquals(listOf(BleGattFailure.ReadFailed), failures)
            assertEquals(0, completed.size)
        }
    }

    @Test
    fun emptyReadIsOwnedAndOversizedOrAbsentSuccessfulReadIsRejected() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Read(characteristic)))
            it.resume()
            it.read(characteristic, true, byteArrayOf())
            assertArrayEquals(byteArrayOf(), values.single())
        }
        for (data in listOf(null, ByteArray(513))) {
            queue().use {
                assertTrue(it.enqueue(BleGattOperation.Read(characteristic)))
                it.resume()
                it.read(characteristic, true, data)
            }
        }
        assertEquals(listOf(BleGattFailure.InvalidValue, BleGattFailure.InvalidValue), failures)
    }

    @Test
    fun nativePermissionExceptionsHaveAFixedTypedOutcome() {
        admission = { throw SecurityException("private platform state") }
        queue().use {
            assertTrue(it.enqueue(write()))
            it.resume()
            assertEquals(listOf(BleGattFailure.Denied), failures)
            assertEquals(0, completed.size)
        }
    }

    @Test
    fun closeCancelsItsWatchdogAndFencesLaterNativeCompletions() {
        val queue = queue()
        assertTrue(queue.enqueue(write()))
        queue.resume()
        queue.close()
        queue.close()
        queue.written(characteristic, true)
        clock.advance(1000)
        assertEquals(1, clock.closes)
        assertEquals(1, calls.size)
        assertEquals(0, completed.size)
        assertEquals(emptyList<BleGattFailure>(), failures)
    }

    @Test
    fun timerReturnedAfterReentrantCloseIsStillReleased() {
        val queue = queue()
        clock.onSchedule = queue::close
        assertTrue(queue.enqueue(write()))
        queue.resume()
        clock.advance(1000)
        assertEquals(1, clock.closes)
        assertEquals(emptyList<BleGattFailure>(), failures)
        assertEquals(0, completed.size)
    }

    @Test
    fun failedLateTimerCleanupRemainsObservableAfterClose() {
        val queue = queue()
        clock.onSchedule = {
            queue.close()
            clock.closeFails = true
        }
        assertTrue(queue.enqueue(write()))
        queue.resume()
        assertEquals(listOf(BleGattFailure.Cleanup), failures)
        assertThrows(BleGattCleanupException::class.java) { queue.close() }
        assertEquals(1, clock.closes)
    }

    @Test
    fun incompleteDiscoveryUsesOnlyItsPreparedDelayBudgetBeforeSubscriptions() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Discover))
            assertTrue(it.enqueue(BleGattOperation.Subscribe(characteristic, descriptor, byteArrayOf(1, 0))))
            it.resume()
            it.discovered(success = true, complete = false)
            clock.advance(2)
            assertEquals(1, calls.size)
            clock.advance(1)
            assertEquals(listOf(BleGattOperation.Discover, BleGattOperation.Discover), calls)
            it.discovered(success = true, complete = true)
            assertTrue(calls.last() is BleGattOperation.Subscribe)
            it.descriptorWritten(characteristic, descriptor, true)
            clock.advance(1000)
            assertEquals(2, completed.size)
            assertEquals(emptyList<BleGattFailure>(), failures)
        }
    }

    @Test
    fun exhaustedDiscoveryStopsWithoutPublishingAReadinessCompletion() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Discover))
            it.resume()
            it.discovered(success = true, complete = false)
            clock.advance(3)
            it.discovered(success = true, complete = false)
            assertEquals(listOf(BleGattFailure.IncompleteDiscovery), failures)
            assertEquals(0, completed.size)
            assertEquals(2, calls.size)
            clock.advance(1000)
            assertEquals(2, calls.size)
        }
    }

    @Test
    fun unsuccessfulDiscoveryDoesNotRetryOrAcceptAnotherCallbackKind() {
        queue().use {
            assertTrue(it.enqueue(BleGattOperation.Discover))
            it.resume()
            it.written(characteristic, true)
            assertEquals(0, completed.size)
            it.discovered(success = false, complete = true)
            assertEquals(listOf(BleGattFailure.DiscoveryFailed), failures)
            clock.advance(1000)
            assertEquals(1, calls.size)
        }
    }

    @Test
    fun reentrantAdmissionCannotStartBeforeThePriorCompletionIsDelivered() {
        queue().use { queue ->
            assertTrue(queue.enqueue(write()))
            queue.resume()
            clock.onCancel = {
                assertTrue(queue.enqueue(BleGattOperation.Read(characteristic)))
                assertEquals(1, calls.size)
                assertEquals(0, completed.size)
            }
            queue.written(characteristic, true)
            assertEquals(1, completed.size)
            assertEquals(2, calls.size)
            queue.read(characteristic, true, byteArrayOf(9))
            assertEquals(2, completed.size)
        }
    }

    @Test
    fun closeDuringTimerCancellationFencesTheCompletion() {
        val queue = queue()
        assertTrue(queue.enqueue(write()))
        queue.resume()
        clock.onCancel = queue::close
        queue.written(characteristic, true)
        assertEquals(0, completed.size)
        assertEquals(1, calls.size)
        assertEquals(emptyList<BleGattFailure>(), failures)
    }

    @Test
    fun admissionDuringIncompleteDiscoveryCancellationStillWaitsForTheSuppliedDelay() {
        queue().use { queue ->
            assertTrue(queue.enqueue(BleGattOperation.Discover))
            queue.resume()
            clock.onCancel = { assertTrue(queue.enqueue(BleGattOperation.Read(other))) }
            queue.discovered(success = true, complete = false)
            assertEquals(listOf(0L), times)
            clock.advance(2)
            assertEquals(listOf(0L), times)
            clock.advance(1)
            assertEquals(listOf(0L, 3L), times)
            queue.discovered(success = true, complete = true)
            assertEquals(3, calls.size)
            queue.read(other, true, byteArrayOf(7))
            assertEquals(2, completed.size)
        }
    }

    @Test
    fun discoveryCallbackDuringWatchdogCancellationCannotConsumeAnUnrelatedBudget() {
        queue(policy = NativeBleRetry(listOf(3), emptyList(), emptyList(), 100)).use { queue ->
            assertTrue(queue.enqueue(BleGattOperation.Discover))
            queue.resume()
            clock.onCancel = { queue.discovered(success = true, complete = false) }
            clock.advance(100)
            assertEquals(emptyList<BleGattFailure>(), failures)
            clock.advance(3)
            assertEquals(listOf(0L, 103L), times)
            queue.discovered(success = true, complete = true)
            assertEquals(listOf(BleGattOperation.Discover), completed)
        }
    }
}
