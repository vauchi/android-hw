// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import app.vauchi.contract.AudioCapability
import java.util.concurrent.Executor

internal class Tasks : Executor {
    private val pending = ArrayDeque<Runnable>()

    override fun execute(task: Runnable) {
        pending.addLast(task)
    }

    fun runAll() {
        while (pending.isNotEmpty()) pending.removeFirst().run()
    }
}

internal class FakeAudioPlatform : AudioPlatform {
    var time = 0L
    var volume = 3
    var denyInput = false
    var outputStartFails = false
    var closeFails = false
    var duringRead: (() -> Unit)? = null
    val chunks = mutableListOf(floatArrayOf(0.25f, -0.5f), floatArrayOf(0.75f))
    val outputs = mutableListOf<Output>()
    val inputs = mutableListOf<Input>()

    override fun capability() = AudioCapability.Full

    override fun output(sampleRate: UInt): PcmOutput = Output().also(outputs::add)

    override fun input(sampleRate: UInt): PcmInput {
        if (denyInput) throw AudioFailure(AudioFailure.Kind.Denied)
        return Input().also(inputs::add)
    }

    inner class Output : PcmOutput {
        var samples = emptyList<Float>()
        var closes = 0

        override fun start(samples: FloatArray) {
            this.samples = samples.toList()
            volume = 8
            if (outputStartFails) throw IllegalStateException("sensitive-native-description")
        }

        override fun close() {
            closes++
            volume = 3
            if (closeFails) throw IllegalStateException("sensitive-native-description")
        }
    }

    inner class Input : PcmInput {
        override val sampleRate = 44100u
        override val blockSize = 4
        var closes = 0
        var reads = 0

        override fun start() {}

        override fun read(buffer: FloatArray): Int {
            duringRead?.invoke()
            val next = chunks[reads++ % chunks.size]
            next.copyInto(buffer)
            time += 1_000_000
            return next.size
        }

        override fun close() {
            closes++
        }
    }
}
