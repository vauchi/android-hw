// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import app.vauchi.contract.AudioCapability
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioRuntimeTest {
    private val platform = FakeAudioPlatform()
    private val playback = Tasks()
    private val capture = Tasks()
    private val callbacks = Tasks()
    private val events = mutableListOf<Event>()
    private val waits = mutableListOf<Long>()
    private var duringPlayback: (() -> Unit)? = null
    private var workerCloses = 0

    private fun runtime(maxSamples: Int = 8) =
        AudioRuntime(
            platform,
            playback,
            capture,
            callbacks,
            events::add,
            nanoTime = { platform.time },
            awaitPlayback = { _, duration ->
                waits.add(duration)
                duringPlayback?.invoke()
            },
            closeWorkers = { workerCloses++ },
            maxSamples = maxSamples,
        )

    private fun emit(samples: List<Float> = listOf(0.25f, -0.5f)) = Command.AudioEmitChallenge(1000u, samples)

    private fun listen() = Command.AudioListenForResponse(48000u, 2uL)

    @Test
    fun playbackOwnsASnapshotAndClosesItsDeviceWithoutAnEchoEvent() {
        val runtime = runtime()
        val samples = mutableListOf(0.25f, -0.5f)
        assertEquals(true, runtime.execute(emit(samples)))
        samples[0] = 0.9f
        playback.runAll()
        callbacks.runAll()

        assertEquals(listOf(0.25f, -0.5f), platform.outputs.single().samples)
        assertEquals(listOf(102L), waits)
        assertEquals(1, platform.outputs.single().closes)
        assertEquals(3, platform.volume)
        assertEquals(emptyList<Event>(), events)
        assertEquals(AudioCapability.Full, runtime.capability())
        runtime.close()
    }

    @Test
    fun captureOwnsThePcmDataAndReportsTheActualDeviceRate() {
        val runtime = runtime()
        assertEquals(true, runtime.execute(listen()))
        capture.runAll()
        platform.chunks[0][0] = 99f
        callbacks.runAll()

        assertEquals(listOf(Event.AudioSamplesRecorded(44100u, listOf(0.25f, -0.5f, 0.75f))), events)
        assertEquals(1, platform.inputs.single().closes)
        assertEquals(2, platform.inputs.single().reads)
        runtime.close()
    }

    @Test
    fun replacementAndStopRejectWorkThatHasNotAcquiredItsDevice() {
        val runtime = runtime()
        assertEquals(true, runtime.execute(emit(listOf(0.1f))))
        assertEquals(true, runtime.execute(emit(listOf(0.2f))))
        playback.runAll()
        assertEquals(listOf(listOf(0.2f)), platform.outputs.map { it.samples })

        assertEquals(true, runtime.execute(listen()))
        assertEquals(true, runtime.execute(Command.AudioStop))
        capture.runAll()
        callbacks.runAll()
        assertEquals(emptyList<Any>(), platform.inputs)
        assertEquals(emptyList<Event>(), events)
        runtime.close()
    }

    @Test
    fun stoppingAfterCaptureBeforeCallbackDeliveryDropsTheQueuedResult() {
        val runtime = runtime()
        assertEquals(true, runtime.execute(listen()))
        capture.runAll()
        assertEquals(1, platform.inputs.single().closes)
        // CC-09: seed 3380547845862876297 also left playback pending before stop.
        assertEquals(true, runtime.execute(emit()))
        assertEquals(true, runtime.execute(Command.AudioStop))
        callbacks.runAll()
        assertEquals(emptyList<Event>(), events)
        playback.runAll()
        assertEquals(emptyList<Any>(), platform.outputs)
        runtime.close()
    }

    @Test
    fun captureAndPlaybackOwnSeparateDevices() {
        val runtime = runtime()
        duringPlayback = {
            assertEquals(0, platform.outputs.single().closes)
            assertEquals(true, runtime.execute(listen()))
            capture.runAll()
            assertEquals(1, platform.inputs.single().closes)
            assertEquals(0, platform.outputs.single().closes)
        }
        assertEquals(true, runtime.execute(emit()))
        playback.runAll()
        callbacks.runAll()
        assertEquals(1, platform.outputs.single().closes)
        assertEquals(3, platform.volume)
        assertEquals(listOf(Event.AudioSamplesRecorded(44100u, listOf(0.25f, -0.5f, 0.75f))), events)
        runtime.close()
    }

    @Test
    fun closeCancelsQueuedWorkAndShutsWorkersDownOnlyOnce() {
        val runtime = runtime()
        assertEquals(true, runtime.execute(emit()))
        assertEquals(true, runtime.execute(listen()))
        runtime.close()
        runtime.close()
        playback.runAll()
        capture.runAll()
        callbacks.runAll()
        assertEquals(emptyList<Any>(), platform.inputs)
        assertEquals(emptyList<Any>(), platform.outputs)
        assertEquals(emptyList<Event>(), events)
        assertEquals(1, workerCloses)
        assertEquals(false, runtime.execute(emit()))
    }

    @Test
    fun deniedInputAndPartialOutputFailureHaveSanitizedNativeOutcomes() {
        val runtime = runtime()
        platform.denyInput = true
        assertEquals(true, runtime.execute(listen()))
        capture.runAll()
        callbacks.runAll()
        assertEquals(listOf(Event.PermissionDenied("audio")), events)

        events.clear()
        platform.outputStartFails = true
        assertEquals(true, runtime.execute(emit()))
        playback.runAll()
        callbacks.runAll()
        assertEquals(listOf(Event.HardwareError(error = "audio_io_failed", transport = "audio")), events)
        assertEquals(1, platform.outputs.single().closes)
        assertEquals(3, platform.volume)
        runtime.close()
    }

    @Test
    fun invalidNativeSamplesAndAllocationLimitsNeverProducePcmEvents() {
        val runtime = runtime()
        platform.chunks.clear()
        platform.chunks.add(floatArrayOf(Float.NaN))
        assertEquals(true, runtime.execute(listen()))
        capture.runAll()
        callbacks.runAll()
        assertEquals(listOf(Event.HardwareError(error = "audio_invalid_samples", transport = "audio")), events)
        assertEquals(1, platform.inputs.single().closes)
        runtime.close()

        events.clear()
        platform.chunks[0] = floatArrayOf(0.25f, -0.5f)
        val limited = runtime(maxSamples = 1)
        assertEquals(true, limited.execute(listen()))
        capture.runAll()
        callbacks.runAll()
        assertEquals(listOf(Event.HardwareError(error = "audio_capacity_exceeded", transport = "audio")), events)
        assertEquals(1, platform.inputs.last().closes)
        limited.close()
    }

    @Test
    fun invalidRequestsAreRefusedBeforeAllocatingOrOpeningDevices() {
        val runtime = runtime()
        val impossible =
            object : AbstractList<Float>() {
                override val size = Int.MAX_VALUE

                override fun get(index: Int): Float = error("must refuse before reading")
            }
        for (command in listOf(
            Command.AudioEmitChallenge(0u, listOf(0f)),
            Command.AudioEmitChallenge(UInt.MAX_VALUE, listOf(0f)),
            emit(emptyList()),
            emit(impossible),
            emit(listOf(Float.POSITIVE_INFINITY)),
            Command.AudioListenForResponse(0u, 1uL),
            Command.AudioListenForResponse(48000u, 0uL),
            Command.AudioListenForResponse(48000u, ULong.MAX_VALUE),
        )) {
            events.clear()
            assertEquals(true, runtime.execute(command))
            playback.runAll()
            capture.runAll()
            callbacks.runAll()
            assertEquals(listOf(Event.HardwareError(error = "audio_invalid_request", transport = "audio")), events)
            assertEquals(emptyList<Any>(), platform.outputs)
            assertEquals(emptyList<Any>(), platform.inputs)
        }
        assertEquals(false, runtime.execute(Command.LocationRequest(1000u)))
        runtime.close()
    }

    @Test
    fun aZeroLengthReadReportsUnavailableInsteadOfSpinning() {
        val runtime = runtime()
        platform.chunks.clear()
        platform.chunks.add(floatArrayOf())
        assertEquals(true, runtime.execute(listen()))
        capture.runAll()
        callbacks.runAll()
        assertEquals(listOf(Event.HardwareUnavailable("audio")), events)
        assertEquals(1, platform.inputs.single().reads)
        assertEquals(1, platform.inputs.single().closes)
        runtime.close()
    }

    @Test
    fun stopStillReleasesCaptureWhenPlaybackCleanupFails() {
        val runtime = runtime()
        duringPlayback = {
            platform.duringRead = {
                platform.closeFails = true
                assertEquals(true, runtime.execute(Command.AudioStop))
            }
            assertEquals(true, runtime.execute(listen()))
            capture.runAll()
        }
        assertEquals(true, runtime.execute(emit()))
        playback.runAll()
        callbacks.runAll()
        assertEquals(1, platform.outputs.single().closes)
        assertEquals(1, platform.inputs.single().closes)
        assertEquals(3, platform.volume)
        assertEquals(listOf(Event.HardwareError(error = "audio_cleanup_failed", transport = "audio")), events)
        runtime.close()
    }
}
