// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import android.media.AudioTrack
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack

// #773: Robolectric4.16 lacks float JNI writes; retain Java validation and lifecycle.
@Implements(AudioTrack::class)
class FloatAudioTrack : ShadowAudioTrack() {
    @RealObject private lateinit var track: AudioTrack

    companion object {
        val writes = mutableListOf<List<Float>>()
        val tracks = mutableListOf<AudioTrack>()
        val formats = mutableListOf<Int>()
        val blocking = mutableListOf<Boolean>()
    }

    @Implementation
    protected fun native_write_float(
        values: FloatArray,
        offset: Int,
        size: Int,
        format: Int,
        isBlocking: Boolean,
    ): Int {
        writes.add(values.copyOfRange(offset, offset + size).toList())
        tracks.add(track)
        formats.add(format)
        blocking.add(isBlocking)
        return size
    }
}
