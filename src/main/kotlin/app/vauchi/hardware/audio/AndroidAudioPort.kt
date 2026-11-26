// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.audio

import android.content.Context
import androidx.core.content.ContextCompat
import app.vauchi.contract.AudioCapability
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** [eventsExecutor] must serialize event delivery with the caller's command execution. */
class AndroidAudioPort(
    context: Context,
    onEvent: (Event) -> Unit,
    eventsExecutor: Executor = ContextCompat.getMainExecutor(context.applicationContext),
) : AutoCloseable {
    private val playback = workers("vauchi-audio-playback")
    private val capture = workers("vauchi-audio-capture")
    private val runtime =
        AudioRuntime(
            platform = AndroidAudioPlatform(context),
            playbackExecutor = playback,
            captureExecutor = capture,
            eventsExecutor = eventsExecutor,
            onEvent = onEvent,
            closeWorkers = {
                playback.shutdownNow()
                capture.shutdownNow()
            },
        )

    fun capability(): AudioCapability = runtime.capability()

    fun execute(command: Command): Boolean = runtime.execute(command)

    override fun close() = runtime.close()

    private fun workers(name: String) = Executors.newFixedThreadPool(2) { task -> Thread(task, name).apply { isDaemon = true } }
}
