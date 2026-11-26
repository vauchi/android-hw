// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

internal fun interface NfcPlatform {
    fun session(
        onApdu: (ByteArray) -> Unit,
        onFailure: (NfcFailure) -> Unit,
    ): NfcSession
}

internal interface NfcSession : AutoCloseable {
    fun start(apdus: List<ByteArray>)

    fun send(apdus: List<ByteArray>)
}

internal enum class NfcFailure { Unavailable, Denied, Io, InvalidFrame, Cleanup }
