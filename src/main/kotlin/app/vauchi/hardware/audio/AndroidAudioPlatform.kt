// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import app.vauchi.contract.AudioCapability
import java.util.concurrent.atomic.AtomicBoolean

internal class AndroidAudioPlatform(
    context: Context,
) : AudioPlatform {
    private val application = context.applicationContext
    private val manager = application.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override fun capability(): AudioCapability {
        val audio = manager ?: return AudioCapability.None
        val rate = audio.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 44100
        if (rate / 2 < 20000) return AudioCapability.None
        val canRecord = hasPermission() && application.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        val canPlay = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).isNotEmpty()
        return when {
            canRecord && canPlay -> AudioCapability.Full
            canPlay -> AudioCapability.EmitOnly
            canRecord -> AudioCapability.ReceiveOnly
            else -> AudioCapability.None
        }
    }

    private fun checkedRate(value: UInt): Int {
        if (value == 0u || value > Int.MAX_VALUE.toUInt()) throw AudioFailure(AudioFailure.Kind.InvalidRequest)
        return value.toInt()
    }

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(application, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun output(sampleRate: UInt): PcmOutput = Output(checkedRate(sampleRate))

    override fun input(sampleRate: UInt): PcmInput {
        val rate = checkedRate(sampleRate)
        if (!hasPermission()) throw AudioFailure(AudioFailure.Kind.Denied)
        return Input(rate)
    }

    private inner class Output(
        private val rate: Int,
    ) : PcmOutput {
        private val closed = AtomicBoolean(false)
        private var track: AudioTrack? = null
        private var originalVolume: Int? = null

        override fun start(samples: FloatArray) {
            check(!closed.get() && track == null) { "Audio output closed or already started" }
            if (samples.isEmpty() || samples.size > MAX_BYTES / 4 || samples.any { !it.isFinite() }) {
                throw AudioFailure(AudioFailure.Kind.InvalidRequest)
            }
            val audio = manager ?: throw AudioFailure(AudioFailure.Kind.Unavailable)
            val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            if (minimum <= 0 || minimum > MAX_BYTES) throw AudioFailure(AudioFailure.Kind.Unavailable)
            originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
            val created =
                AudioTrack
                    .Builder()
                    .setAudioFormat(
                        AudioFormat
                            .Builder()
                            .setSampleRate(
                                rate,
                            ).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    ).setBufferSizeInBytes(maxOf(minimum, samples.size * 4))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            track = created
            if (created.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) != samples.size) {
                throw AudioFailure(AudioFailure.Kind.Unavailable)
            }
            created.play()
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val owned = track
            val volume = originalVolume
            track = null
            originalVolume = null
            try {
                if (owned?.playState == AudioTrack.PLAYSTATE_PLAYING) owned.stop()
            } finally {
                try {
                    owned?.release()
                } finally {
                    if (volume != null) manager?.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
                }
            }
        }
    }

    private inner class Input(
        private val rate: Int,
    ) : PcmInput {
        private val closed = AtomicBoolean(false)

        @Volatile private var record: AudioRecord? = null
        private var frames = 0
        override val sampleRate: UInt get() =
            owned().sampleRate.let { value ->
                if (value <= 0) throw AudioFailure(AudioFailure.Kind.Unavailable)
                value.toUInt()
            }
        override val blockSize: Int get() {
            owned()
            return frames
        }

        private fun owned(): AudioRecord = record ?: throw AudioFailure(AudioFailure.Kind.Unavailable)

        @SuppressLint("MissingPermission") // Checked again at acquisition; Core receives denial when permission was revoked.
        override fun start() {
            check(!closed.get() && record == null) { "Audio input closed or already started" }
            if (!hasPermission()) throw AudioFailure(AudioFailure.Kind.Denied)
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            if (minimum <= 0 || minimum > MAX_BYTES / 2) throw AudioFailure(AudioFailure.Kind.Unavailable)
            val bytes = minimum * 2
            val created =
                AudioRecord(MediaRecorder.AudioSource.UNPROCESSED, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT, bytes)
            record = created
            frames = bytes / 4
            if (created.state != AudioRecord.STATE_INITIALIZED) throw AudioFailure(AudioFailure.Kind.Unavailable)
            created.startRecording()
        }

        override fun read(buffer: FloatArray): Int = owned().read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val owned = record
            record = null
            try {
                if (owned?.recordingState == AudioRecord.RECORDSTATE_RECORDING) owned.stop()
            } finally {
                owned?.release()
            }
        }
    }

    private companion object {
        const val MAX_BYTES = 8 * 1024 * 1024
    }
}
