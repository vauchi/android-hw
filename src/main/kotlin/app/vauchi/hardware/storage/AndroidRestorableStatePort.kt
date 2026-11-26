// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.content.Context
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/** Invoke storage operations on the hardware executor; they commit synchronously. */
class AndroidRestorableStatePort(
    context: Context,
    private val onEvent: (Event) -> Unit,
) {
    private val application = context.applicationContext
    private val guard = Any()

    private fun preferences() = application.getSharedPreferences("vauchi_hardware_restorable_state", Context.MODE_PRIVATE)

    fun read(): String? =
        synchronized(guard) {
            try {
                val encoded = preferences().getString("opaque_value_v1", null) ?: return@synchronized null
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Base64.getDecoder().decode(encoded)))
                    .toString()
            } catch (_: Exception) {
                onEvent(Event.HardwareError(error = "state_read_failed", transport = "storage"))
                null
            }
        }

    fun execute(command: Command): Boolean {
        if (command !is Command.SaveRestorableState) return false
        synchronized(guard) {
            val committed =
                try {
                    // SharedPreferences uses XML; an opaque Core string may contain XML control bytes.
                    val bytes =
                        Charsets.UTF_8
                            .newEncoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .encode(CharBuffer.wrap(command.state))
                    val encoded = Charsets.US_ASCII.decode(Base64.getEncoder().encode(bytes)).toString()
                    preferences().edit().putString("opaque_value_v1", encoded).commit()
                } catch (_: Exception) {
                    false
                }
            if (!committed) onEvent(Event.HardwareError(error = "state_save_failed", transport = "storage"))
        }
        return true
    }
}
