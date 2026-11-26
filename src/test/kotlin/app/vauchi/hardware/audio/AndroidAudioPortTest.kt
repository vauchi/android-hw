// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import android.Manifest
import android.app.Application
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.AudioCapability
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidAudioPortTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun publicPortProbesTheDeviceAndDeliversTypedErrorsOnTheDefaultExecutor() {
        shadowOf(context).denyPermissions(Manifest.permission.RECORD_AUDIO)
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        shadowOf(manager).setOutputDevices(
            listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()),
        )
        val events = mutableListOf<Event>()
        val port = AndroidAudioPort(context, events::add)
        try {
            assertEquals(AudioCapability.EmitOnly, port.capability())
            assertFalse(port.execute(Command.LocationRequest(1000u)))
            assertTrue(port.execute(Command.AudioEmitChallenge(sampleRate = 0u, samples = listOf(0.25f))))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(Event.HardwareError(error = "audio_invalid_request", transport = "audio")), events)
        } finally {
            port.close()
        }
    }

    @Test
    fun closingDropsPendingEventsAndRejectsFurtherNativeWork() {
        val pending = ArrayDeque<Runnable>()
        val events = mutableListOf<Event>()
        val port = AndroidAudioPort(context, events::add, java.util.concurrent.Executor(pending::addLast))
        assertTrue(port.execute(Command.AudioEmitChallenge(sampleRate = 0u, samples = listOf(0.25f))))
        assertEquals(1, pending.size)
        port.close()
        port.close()
        pending.removeFirst().run()
        assertTrue(events.isEmpty())
        assertFalse(port.execute(Command.AudioListenForResponse(sampleRate = 48000u, timeoutMs = 1u)))
    }
}
