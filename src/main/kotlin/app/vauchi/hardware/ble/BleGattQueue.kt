// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.UUID

internal class BleGattQueue(
    retry: NativeBleRetry,
    private val maximumOperations: Int,
    private val maximumBytes: Int,
    private val scheduler: BleGattScheduler,
    private val perform: (BleGattOperation) -> BleGattAdmission,
    private val onComplete: (BleGattOperation, ByteArray?) -> Unit,
    private val onFailure: (BleGattFailure) -> Unit,
) : AutoCloseable {
    private class Work(
        val operation: BleGattOperation,
        val bytes: Int,
    ) {
        var inFlight = false
        var busy = 0
        var missing = 0
        var incomplete = 0
        var generation = Token()
    }

    private class Token

    private enum class TimerKind { Watchdog, Retry, WaitForAccepted }

    private class Timer(
        val token: Token,
        val work: Work,
        val generation: Token,
        val kind: TimerKind,
    ) {
        var handle: AutoCloseable? = null
    }

    private val monitor = Any()
    private val retry =
        NativeBleRetry(
            delays(retry.incompleteDiscoveryDelaysMillis),
            delays(retry.missingAttributeDelaysMillis),
            delays(retry.busyOrTimeoutDelaysMillis),
            retry.operationTimeoutMillis,
        )
    private val pending = ArrayDeque<Work>()
    private var current: Work? = null
    private var timer: Timer? = null
    private var pumping: Token? = null
    private var transition: Token? = null
    private var bytes = 0L
    private var suspended = true
    private var closed = false
    private var cleanupFailed = false
    private var cleanupSignaled = false

    init {
        require(maximumOperations in 1..4096 && maximumBytes in 1..2 * 1024 * 1024) { "invalid GATT queue budget" }
        require(retry.operationTimeoutMillis in 0..4294967295L) { "invalid GATT operation timeout" }
    }

    fun enqueue(operation: BleGattOperation): Boolean {
        if (synchronized(monitor) { closed }) return false
        val owned =
            try {
                copy(operation)
            } catch (_: IllegalArgumentException) {
                fail(BleGattFailure.InvalidValue)
                return false
            }
        val cost =
            when (owned) {
                BleGattOperation.Discover -> 0
                is BleGattOperation.Read -> 0
                is BleGattOperation.Write -> owned.data.size
                is BleGattOperation.Subscribe -> owned.data.size
            }
        val accepted =
            synchronized(monitor) {
                if (closed) return false
                if (pending.size + (if (current == null) 0 else 1) >= maximumOperations || bytes + cost > maximumBytes) {
                    false
                } else {
                    pending.addLast(Work(owned, cost))
                    bytes += cost
                    true
                }
            }
        if (!accepted) {
            fail(BleGattFailure.Capacity)
            return false
        }
        pump()
        return true
    }

    fun resume() {
        synchronized(monitor) {
            if (closed) return
            suspended = false
        }
        pump()
    }

    private fun pump() {
        val token = Token()
        synchronized(monitor) {
            if (closed || suspended || pumping != null) return
            pumping = token
        }
        try {
            while (true) {
                val (work, generation) =
                    synchronized(monitor) {
                        if (closed || suspended || transition != null || timer != null || current?.inFlight == true) {
                            pumping = null
                            return
                        }
                        val next = current ?: pending.pollFirst()?.also { current = it }
                        if (next == null) {
                            pumping = null
                            return
                        }
                        next.inFlight = true
                        next.generation = Token()
                        next to next.generation
                    }
                val result =
                    try {
                        perform(copy(work.operation))
                    } catch (_: SecurityException) {
                        fail(BleGattFailure.Denied, work, generation)
                        continue
                    } catch (_: Exception) {
                        fail(BleGattFailure.Io, work, generation)
                        continue
                    }
                when (result) {
                    BleGattAdmission.Accepted -> {
                        arm(work, generation, TimerKind.Watchdog, retry.operationTimeoutMillis)
                    }

                    BleGattAdmission.Busy, BleGattAdmission.MissingAttribute -> {
                        synchronized(monitor) { if (current === work && work.generation === generation) work.inFlight = false }
                        backoff(work, generation, result == BleGattAdmission.MissingAttribute)
                    }
                }
            }
        } finally {
            synchronized(monitor) { if (pumping === token) pumping = null }
        }
    }

    private fun backoff(
        work: Work,
        generation: Token,
        missing: Boolean,
        incomplete: Boolean = false,
    ) {
        val delay =
            synchronized(monitor) {
                if (closed || current !== work || work.generation !== generation) return
                val (sequence, index) =
                    when {
                        incomplete -> retry.incompleteDiscoveryDelaysMillis to work.incomplete++
                        missing -> retry.missingAttributeDelaysMillis to work.missing++
                        else -> retry.busyOrTimeoutDelaysMillis to work.busy++
                    }
                sequence.getOrNull(index)
            }
        if (delay == null) {
            val reason =
                when {
                    incomplete -> BleGattFailure.IncompleteDiscovery
                    missing -> BleGattFailure.MissingAttribute
                    else -> BleGattFailure.RetryExhausted
                }
            fail(reason, work, generation)
            return
        }
        val kind = synchronized(monitor) { if (work.inFlight) TimerKind.WaitForAccepted else TimerKind.Retry }
        arm(work, generation, kind, delay)
    }

    private fun arm(
        work: Work,
        generation: Token,
        kind: TimerKind,
        delay: Long,
    ) {
        val token = Token()
        val slot =
            synchronized(monitor) {
                if (closed || current !== work || work.generation !== generation || timer != null) return
                Timer(token, work, generation, kind).also { timer = it }
            }
        val weak = WeakReference(this)
        val handle =
            try {
                scheduler.schedule(delay) { weak.get()?.fired(token) }
            } catch (_: Exception) {
                fail(BleGattFailure.Io, work, generation)
                return
            }
        val adopted =
            synchronized(monitor) {
                if (!closed && timer === slot) {
                    slot.handle = handle
                    true
                } else {
                    false
                }
            }
        if (!adopted && !cancel(handle)) fail(BleGattFailure.Cleanup)
    }

    private fun fired(token: Token) {
        val slot =
            synchronized(monitor) {
                val active = timer
                if (closed || active?.token !== token || current !== active.work) return
                timer = null
                active
            }
        if (!cancel(slot.handle)) {
            fail(BleGattFailure.Cleanup)
            return
        }
        when (slot.kind) {
            TimerKind.Watchdog -> backoff(slot.work, slot.generation, false)

            // Accepted Android requests have no attempt id; replaying one could misattribute its late completion.
            TimerKind.WaitForAccepted -> arm(slot.work, slot.generation, TimerKind.Watchdog, retry.operationTimeoutMillis)

            TimerKind.Retry -> pump()
        }
    }

    fun discovered(
        success: Boolean,
        complete: Boolean,
    ) {
        if (!success || complete) {
            complete({ it == BleGattOperation.Discover }, success, null)
            return
        }
        val token = Token()
        val (work, slot) =
            synchronized(monitor) {
                val work = current
                if (closed || work?.operation != BleGattOperation.Discover || !work.inFlight) return
                work.inFlight = false
                work.generation = token
                transition = token
                work to timer.also { timer = null }
            }
        try {
            if (!cancel(slot?.handle)) {
                fail(BleGattFailure.Cleanup)
                return
            }
            backoff(work, token, missing = false, incomplete = true)
        } finally {
            finishTransition(token)
        }
    }

    fun written(
        characteristic: UUID,
        success: Boolean,
    ) = complete({
        it is BleGattOperation.Write && it.characteristic == characteristic
    }, success, null)

    fun read(
        characteristic: UUID,
        success: Boolean,
        value: ByteArray?,
    ) = complete({
        it is BleGattOperation.Read &&
            it.characteristic == characteristic
    }, success, value)

    fun descriptorWritten(
        characteristic: UUID,
        descriptor: UUID,
        success: Boolean,
    ) = complete({ it is BleGattOperation.Subscribe && it.characteristic == characteristic && it.descriptor == descriptor }, success, null)

    private fun complete(
        matches: (BleGattOperation) -> Boolean,
        success: Boolean,
        value: ByteArray?,
    ) {
        var fault: BleGattFailure? = null
        var failedWork: Work? = null
        var owned: ByteArray? = null
        val token = Token()
        val finished =
            synchronized(monitor) {
                val work = current
                if (closed || work == null || !work.inFlight || !matches(work.operation)) return
                when {
                    !success -> {
                        fault =
                            when (work.operation) {
                                BleGattOperation.Discover -> BleGattFailure.DiscoveryFailed
                                is BleGattOperation.Read -> BleGattFailure.ReadFailed
                                is BleGattOperation.Write -> BleGattFailure.WriteFailed
                                is BleGattOperation.Subscribe -> BleGattFailure.SubscriptionFailed
                            }
                        failedWork = work
                        null
                    }

                    work.operation is BleGattOperation.Read && (value == null || value.size > 512) -> {
                        fault = BleGattFailure.InvalidValue
                        failedWork = work
                        null
                    }

                    else -> {
                        if (work.operation is BleGattOperation.Read) owned = value!!.copyOf()
                        current = null
                        transition = token
                        bytes -= work.bytes
                        val previous = timer.also { timer = null }
                        work to previous
                    }
                }
            }
        fault?.let {
            fail(it, failedWork)
            return
        }
        if (finished == null) return
        try {
            if (!cancel(finished.second?.handle)) {
                fail(BleGattFailure.Cleanup)
                return
            }
            if (synchronized(monitor) { closed }) return
            onComplete(copy(finished.first.operation), owned)
        } catch (_: Exception) {
            fail(BleGattFailure.Io)
        } finally {
            finishTransition(token)
        }
    }

    private fun finishTransition(token: Token) {
        synchronized(monitor) { if (transition === token) transition = null }
        pump()
    }

    private fun cancel(handle: AutoCloseable?): Boolean =
        try {
            handle?.close()
            true
        } catch (_: Exception) {
            synchronized(monitor) { cleanupFailed = true }
            false
        }

    private fun fail(
        reason: BleGattFailure,
        expected: Work? = null,
        generation: Token? = null,
    ) {
        val slot =
            synchronized(monitor) {
                if (expected != null && current !== expected) return
                if (generation != null && expected?.generation !== generation) return
                if (reason == BleGattFailure.Cleanup) {
                    cleanupFailed = true
                    if (cleanupSignaled) return
                    cleanupSignaled = true
                } else if (closed) {
                    return
                }
                closed = true
                current = null
                pending.clear()
                bytes = 0
                timer.also { timer = null }
            }
        val result = if (cancel(slot?.handle)) reason else BleGattFailure.Cleanup
        if (result == BleGattFailure.Cleanup && reason != BleGattFailure.Cleanup) {
            synchronized(monitor) {
                if (cleanupSignaled) return
                cleanupSignaled = true
            }
        } else if (result != BleGattFailure.Cleanup && synchronized(monitor) { cleanupSignaled }) {
            return
        }
        onFailure(result)
    }

    override fun close() {
        val slot =
            synchronized(monitor) {
                if (closed) {
                    if (cleanupFailed) throw BleGattCleanupException()
                    return
                }
                closed = true
                current = null
                pending.clear()
                bytes = 0
                timer.also { timer = null }
            }
        if (!cancel(slot?.handle)) throw BleGattCleanupException()
    }

    private companion object {
        fun delays(values: List<Long>): List<Long> =
            NativeBleValues.bounded(values, 32).onEach {
                require(it in 0..4294967295L) { "invalid GATT retry delay" }
            }

        fun copy(operation: BleGattOperation): BleGattOperation =
            when (operation) {
                BleGattOperation.Discover -> {
                    BleGattOperation.Discover
                }

                is BleGattOperation.Read -> {
                    operation.copy()
                }

                is BleGattOperation.Write -> {
                    require(operation.data.size <= 512 && operation.mode in 1..2) { "invalid GATT write" }
                    operation.copy(data = operation.data.copyOf())
                }

                is BleGattOperation.Subscribe -> {
                    require(operation.data.size <= 512) { "invalid GATT subscription" }
                    operation.copy(data = operation.data.copyOf())
                }
            }
    }
}
