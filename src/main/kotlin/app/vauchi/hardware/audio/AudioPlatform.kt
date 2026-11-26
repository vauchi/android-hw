// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import app.vauchi.contract.AudioCapability

internal interface AudioPlatform {
    fun capability(): AudioCapability

    fun output(sampleRate: UInt): PcmOutput

    fun input(sampleRate: UInt): PcmInput
}

internal interface PcmOutput : AutoCloseable {
    fun start(samples: FloatArray)
}

internal interface PcmInput : AutoCloseable {
    val sampleRate: UInt
    val blockSize: Int

    fun start()

    fun read(buffer: FloatArray): Int
}

internal class AudioFailure(
    val kind: Kind,
) : IllegalStateException("Native audio unavailable") {
    enum class Kind { Denied, Unavailable, InvalidRequest, InvalidSamples, Capacity, Cleanup }
}
