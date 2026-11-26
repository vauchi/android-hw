// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import app.vauchi.contract.AudioCapability
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

internal class AudioRuntime(
    private val platform: AudioPlatform,
    private val playbackExecutor: Executor,
    private val captureExecutor: Executor,
    private val eventsExecutor: Executor,
    private val onEvent: (Event) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val awaitPlayback: (AudioOperationSlot.Operation, Long) -> Unit = { operation, duration -> operation.await(duration) },
    private val closeWorkers: () -> Unit = {},
    private val maxSamples: Int = 2 * 1024 * 1024,
) : AutoCloseable {
    private val playback = AudioOperationSlot()
    private val capture = AudioOperationSlot()
    private val closed = AtomicBoolean(false)

    init {
        // #773: bound a native PCM allocation to 8 MiB, independently of request duration.
        require(maxSamples in 1..2 * 1024 * 1024)
    }

    fun capability(): AudioCapability = platform.capability()

    fun execute(command: Command): Boolean {
        if (closed.get()) return false
        when (command) {
            is Command.AudioEmitChallenge -> play(command)
            is Command.AudioListenForResponse -> record(command)
            Command.AudioStop -> stop()
            else -> return false
        }
        return true
    }

    private fun prepare(slot: AudioOperationSlot): AudioOperationSlot.Request? {
        try {
            slot.stop()
        } catch (_: Exception) {
            diagnostic()
            return null
        }
        return slot.reserve()
    }

    private fun validRate(rate: UInt): Boolean = rate in 1u..Int.MAX_VALUE.toUInt()

    private fun play(command: Command.AudioEmitChallenge) {
        val request = prepare(playback) ?: return
        val samples =
            try {
                val count = command.samples.size
                if (!validRate(command.sampleRate) || count !in 1..maxSamples) throw AudioFailure(AudioFailure.Kind.InvalidRequest)
                FloatArray(count) { index -> command.samples[index] }.also { owned ->
                    if (owned.any { !it.isFinite() }) throw AudioFailure(AudioFailure.Kind.InvalidRequest)
                }
            } catch (_: Exception) {
                post(playback, request, failure(AudioFailure(AudioFailure.Kind.InvalidRequest)))
                return
            }
        playbackExecutor.execute {
            if (closed.get()) return@execute
            var output: PcmOutput? = null
            try {
                playback.run(
                    request = request,
                    start = {
                        output = platform.output(command.sampleRate)
                        output!!.start(samples)
                    },
                    stop = { release(output) },
                ) { operation ->
                    awaitPlayback(operation, samples.size.toLong() * 1000 / command.sampleRate.toLong() + 100)
                }
            } catch (error: Exception) {
                post(playback, request, failure(error))
            }
        }
    }

    private fun record(command: Command.AudioListenForResponse) {
        val request = prepare(capture) ?: return
        if (!validRate(command.sampleRate) || command.timeoutMs == 0uL || command.timeoutMs > Long.MAX_VALUE.toULong()) {
            post(capture, request, failure(AudioFailure(AudioFailure.Kind.InvalidRequest)))
            return
        }
        captureExecutor.execute {
            if (closed.get()) return@execute
            var input: PcmInput? = null
            val event =
                try {
                    capture.run(
                        request = request,
                        start = {
                            input = platform.input(command.sampleRate)
                            input!!.start()
                        },
                        stop = { release(input) },
                    ) { operation -> collect(input!!, operation, command.timeoutMs.toLong()) }
                } catch (error: Exception) {
                    failure(error)
                }
            if (event != null) post(capture, request, event)
        }
    }

    private fun collect(
        input: PcmInput,
        operation: AudioOperationSlot.Operation,
        timeoutMs: Long,
    ): Event {
        val rate = input.sampleRate
        if (!validRate(rate)) throw AudioFailure(AudioFailure.Kind.Unavailable)
        val buffer = FloatArray(input.blockSize.coerceIn(1, 16384))
        val samples = PcmBuffer(maxSamples)
        val started = nanoTime()
        while (operation.isActive && (nanoTime() - started) / 1_000_000 < timeoutMs) {
            val read =
                try {
                    input.read(buffer)
                } catch (error: Exception) {
                    if (!operation.isActive) break
                    throw error
                }
            if (!operation.isActive) break
            if (read <= 0) throw AudioFailure(AudioFailure.Kind.Unavailable)
            samples.append(buffer, read)
        }
        return Event.AudioSamplesRecorded(sampleRate = rate, samples = samples.finish())
    }

    private fun post(
        slot: AudioOperationSlot,
        request: AudioOperationSlot.Request,
        event: Event,
    ) {
        eventsExecutor.execute { if (!closed.get()) slot.deliver(request) { onEvent(event) } }
    }

    private fun release(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (_: Exception) {
            throw AudioFailure(AudioFailure.Kind.Cleanup)
        }
    }

    private fun failure(error: Exception): Event =
        when ((error as? AudioFailure)?.kind) {
            AudioFailure.Kind.Denied -> Event.PermissionDenied("audio")
            AudioFailure.Kind.Unavailable -> Event.HardwareUnavailable("audio")
            AudioFailure.Kind.InvalidRequest -> Event.HardwareError(error = "audio_invalid_request", transport = "audio")
            AudioFailure.Kind.InvalidSamples -> Event.HardwareError(error = "audio_invalid_samples", transport = "audio")
            AudioFailure.Kind.Capacity -> Event.HardwareError(error = "audio_capacity_exceeded", transport = "audio")
            AudioFailure.Kind.Cleanup -> Event.HardwareError(error = "audio_cleanup_failed", transport = "audio")
            null -> Event.HardwareError(error = "audio_io_failed", transport = "audio")
        }

    private fun diagnostic() = eventsExecutor.execute { onEvent(failure(AudioFailure(AudioFailure.Kind.Cleanup))) }

    private fun stop() {
        var failed = false
        for (slot in listOf(playback, capture)) {
            try {
                slot.stop()
            } catch (_: Exception) {
                failed = true
            }
        }
        if (failed) diagnostic()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            stop()
        } finally {
            closeWorkers()
        }
    }
}
