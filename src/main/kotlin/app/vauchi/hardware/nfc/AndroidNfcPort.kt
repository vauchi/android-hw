// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.content.Context
import androidx.core.content.ContextCompat
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** [eventsExecutor] must serialize event delivery with the caller's command execution. */
class AndroidNfcPort(
    context: Context,
    onEvent: (Event) -> Unit,
    readerHost: NfcReaderHost? = null,
    eventsExecutor: Executor = ContextCompat.getMainExecutor(context.applicationContext),
) : AutoCloseable {
    private val io = Executors.newSingleThreadExecutor { task -> Thread(task, "vauchi-nfc-io").apply { isDaemon = true } }
    private val platform = AndroidNfcPlatform(context, readerHost, ContextCompat.getMainExecutor(context.applicationContext), io)
    private val runtime = NfcRuntime(platform, eventsExecutor, onEvent)

    fun isAvailable(): Boolean = platform.isAvailable()

    fun execute(command: Command): Boolean = runtime.execute(command)

    override fun close() {
        try {
            runtime.close()
        } finally {
            io.shutdownNow()
        }
    }
}
