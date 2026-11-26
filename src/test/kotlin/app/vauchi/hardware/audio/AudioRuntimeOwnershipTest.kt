// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioRuntimeOwnershipTest {
    private enum class Operation { Emit, Listen, RunPlayback, RunCapture, Deliver, Stop, Close }

    @Test
    fun randomQueuesKeepOnlyTheLatestUnstoppedCaptureAndReleaseEveryDevice() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.enum<Operation>(), 1..40)) { operations ->
                val platform = FakeAudioPlatform()
                val playback = Tasks()
                val capture = Tasks()
                val callbacks = Tasks()
                val observed = mutableListOf<Event>()
                val expected = mutableListOf<Event>()
                var workerCloses = 0
                val runtime =
                    AudioRuntime(
                        platform,
                        playback,
                        capture,
                        callbacks,
                        observed::add,
                        nanoTime = { platform.time },
                        awaitPlayback = { _, _ -> },
                        closeWorkers = { workerCloses++ },
                        maxSamples = 8,
                    )
                var closed = false
                var next = 0
                var latestPlayback: Int? = null
                var latestCapture: Int? = null
                val queuedPlayback = mutableListOf<Int>()
                val queuedCapture = mutableListOf<Int>()
                val queuedResults = mutableListOf<Int>()
                var outputs = 0
                var inputs = 0
                try {
                    for (operation in operations) {
                        when (operation) {
                            Operation.Emit -> {
                                assertEquals(!closed, runtime.execute(Command.AudioEmitChallenge(48000u, listOf(0.25f))))
                                if (!closed) {
                                    latestPlayback = ++next
                                    queuedPlayback.add(next)
                                }
                            }

                            Operation.Listen -> {
                                assertEquals(!closed, runtime.execute(Command.AudioListenForResponse(48000u, 2uL)))
                                if (!closed) {
                                    latestCapture = ++next
                                    queuedCapture.add(next)
                                }
                            }

                            Operation.RunPlayback -> {
                                if (!closed && latestPlayback in queuedPlayback) outputs++
                                queuedPlayback.clear()
                                playback.runAll()
                            }

                            Operation.RunCapture -> {
                                if (!closed && latestCapture in queuedCapture) {
                                    inputs++
                                    queuedResults.add(latestCapture!!)
                                }
                                queuedCapture.clear()
                                capture.runAll()
                            }

                            Operation.Deliver -> {
                                for (result in queuedResults) {
                                    if (!closed && result == latestCapture) {
                                        expected.add(Event.AudioSamplesRecorded(44100u, listOf(0.25f, -0.5f, 0.75f)))
                                    }
                                }
                                queuedResults.clear()
                                callbacks.runAll()
                            }

                            Operation.Stop -> {
                                assertEquals(!closed, runtime.execute(Command.AudioStop))
                                latestPlayback = null
                                latestCapture = null
                            }

                            Operation.Close -> {
                                runtime.close()
                                closed = true
                                latestPlayback = null
                                latestCapture = null
                            }
                        }
                        assertEquals(expected, observed)
                        assertEquals(outputs, platform.outputs.size)
                        assertEquals(inputs, platform.inputs.size)
                        assertEquals(List(outputs) { 1 }, platform.outputs.map { it.closes })
                        assertEquals(List(inputs) { 1 }, platform.inputs.map { it.closes })
                        assertEquals(3, platform.volume)
                    }
                } finally {
                    runtime.close()
                    playback.runAll()
                    capture.runAll()
                    callbacks.runAll()
                }
                assertEquals(1, workerCloses)
            }
        }
}
