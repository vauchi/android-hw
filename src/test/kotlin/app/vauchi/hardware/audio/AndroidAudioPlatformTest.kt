// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.AudioCapability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioRecord
import org.robolectric.shadows.ShadowAudioTrack

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [FloatAudioTrack::class])
class AndroidAudioPlatformTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val platform = AndroidAudioPlatform(context)

    @Before
    fun prepareAudioDevices() {
        FloatAudioTrack.writes.clear()
        FloatAudioTrack.tracks.clear()
        FloatAudioTrack.formats.clear()
        FloatAudioTrack.blocking.clear()
        ShadowAudioTrack.enableIllegalStateOnPlay(false)
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        shadowOf(
            manager,
        ).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, 3, 0)
    }

    @After
    fun clearAudioSources() {
        ShadowAudioRecord.clearSource()
        ShadowAudioTrack.enableIllegalStateOnPlay(false)
    }

    @Test
    fun playbackWritesNativeMonoFloatsAndRestoresTheMusicVolume() {
        val output = platform.output(48000u)
        try {
            output.start(floatArrayOf(0.25f, -0.5f))
            assertEquals(listOf(listOf(0.25f, -0.5f)), FloatAudioTrack.writes)
            assertEquals(listOf(AudioFormat.ENCODING_PCM_FLOAT), FloatAudioTrack.formats)
            assertEquals(listOf(true), FloatAudioTrack.blocking)
            assertEquals(1, FloatAudioTrack.tracks.single().channelCount)
            assertEquals(AudioTrack.PLAYSTATE_PLAYING, FloatAudioTrack.tracks.single().playState)
            assertEquals(manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC), manager.getStreamVolume(AudioManager.STREAM_MUSIC))
        } finally {
            output.close()
        }
        output.close()
        assertEquals(AudioTrack.STATE_UNINITIALIZED, FloatAudioTrack.tracks.single().state)
        assertEquals(3, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun failedPlaybackStillReleasesTheTrackAndRestoresVolume() {
        ShadowAudioTrack.enableIllegalStateOnPlay(true)
        val output = platform.output(48000u)
        try {
            output.start(floatArrayOf(0.25f))
            fail("Expected native playback refusal")
        } catch (_: IllegalStateException) {
            assertEquals(1, FloatAudioTrack.tracks.size)
        } finally {
            output.close()
        }
        assertEquals(AudioTrack.STATE_UNINITIALIZED, FloatAudioTrack.tracks.single().state)
        assertEquals(3, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test
    fun recordingRequiresAnActualMicrophonePermission() {
        try {
            platform.input(48000u)
            fail("Expected microphone permission refusal")
        } catch (error: AudioFailure) {
            assertEquals(AudioFailure.Kind.Denied, error.kind)
        }
    }

    @Test
    fun recordingRetainsNativeFloatsAndReportsItsOperatingRate() {
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowAudioRecord.setSource(
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInFloatArray(
                    buffer: FloatArray,
                    offset: Int,
                    size: Int,
                    blocking: Boolean,
                ): Int {
                    buffer[offset] = 0.25f
                    buffer[offset + 1] = -0.5f
                    return 2
                }
            },
        )
        val input = platform.input(48000u)
        try {
            input.start()
            val buffer = FloatArray(4)
            assertEquals(2, input.read(buffer))
            assertEquals(listOf(0.25f, -0.5f, 0f, 0f), buffer.toList())
            assertEquals(48000u, input.sampleRate)
        } finally {
            input.close()
        }
        input.close()
        try {
            input.read(FloatArray(4))
            fail("Expected a released input to refuse reads")
        } catch (error: AudioFailure) {
            assertEquals(AudioFailure.Kind.Unavailable, error.kind)
        }
    }

    @Test
    fun capabilitiesReflectPermissionAndAvailableInputOutputHardware() {
        assertEquals(AudioCapability.EmitOnly, platform.capability())
        shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(AudioCapability.Full, platform.capability())
        shadowOf(manager).setOutputDevices(emptyList())
        assertEquals(AudioCapability.ReceiveOnly, platform.capability())
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_MICROPHONE, false)
        assertEquals(AudioCapability.None, platform.capability())
    }

    @Test
    fun invalidRatesAreRefusedBeforeAnyVolumeChange() {
        for (rate in listOf(0u, UInt.MAX_VALUE)) {
            for (create in listOf<() -> AutoCloseable>({ platform.output(rate) }, { platform.input(rate) })) {
                try {
                    create()
                    fail("Expected an unrepresentable native rate to be refused")
                } catch (error: AudioFailure) {
                    assertEquals(AudioFailure.Kind.InvalidRequest, error.kind)
                }
            }
        }
        assertEquals(3, manager.getStreamVolume(AudioManager.STREAM_MUSIC))
        assertEquals(emptyList<Any>(), FloatAudioTrack.tracks)
    }
}
