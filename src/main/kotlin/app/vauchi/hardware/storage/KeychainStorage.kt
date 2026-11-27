// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

interface LegacyBootstrapKey {
    fun load(): ByteArray?

    fun delete()
}

sealed class KeychainFailure private constructor(
    message: String,
) : Exception(message) {
    class AuthenticationRequired : KeychainFailure("Native authentication required")

    class KeyInvalidated : KeychainFailure("Native key invalidated")

    class OperationFailed : KeychainFailure("Native keychain operation failed")
}

internal interface KeychainFiles {
    fun validate(name: String)

    fun read(name: String): ByteArray?

    fun write(
        name: String,
        bytes: ByteArray,
    )

    fun delete(name: String)

    fun isEmpty(): Boolean
}
