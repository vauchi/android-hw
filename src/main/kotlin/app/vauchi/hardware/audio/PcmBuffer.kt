// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

internal class PcmBuffer(
    private val limit: Int,
) {
    private var values = FloatArray(minOf(limit, 4096))
    private var size = 0

    fun append(
        source: FloatArray,
        count: Int,
    ) {
        if (count < 0 || count > source.size) throw AudioFailure(AudioFailure.Kind.InvalidSamples)
        if (count > limit - size) throw AudioFailure(AudioFailure.Kind.Capacity)
        for (index in 0 until count) if (!source[index].isFinite()) throw AudioFailure(AudioFailure.Kind.InvalidSamples)
        val needed = size + count
        if (needed > values.size) values = values.copyOf(minOf(limit, maxOf(needed, values.size * 2)))
        source.copyInto(values, size, 0, count)
        size = needed
    }

    fun finish(): List<Float> = Samples(values.copyOf(size))

    private class Samples(
        private val values: FloatArray,
    ) : AbstractList<Float>() {
        override val size get() = values.size

        override fun get(index: Int): Float = values[index]

        override fun toString(): String = "PcmSamples"
    }
}
