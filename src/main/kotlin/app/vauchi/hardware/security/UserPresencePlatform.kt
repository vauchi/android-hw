// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import app.vauchi.contract.UserPresenceBinding
import javax.crypto.Cipher

interface UserPresenceKeystore {
    fun newEncryptCipher(binding: UserPresenceBinding): Cipher

    fun decryptCipher(iv: ByteArray): Cipher?

    fun delete()
}

interface UserPresencePrompt {
    suspend fun authenticate(
        reason: String,
        cipher: Cipher,
        binding: UserPresenceBinding?,
    ): UserPresenceCheck
}

sealed interface UserPresenceCheck {
    class Unlocked(
        val cipher: Cipher,
    ) : UserPresenceCheck

    data object Cancelled : UserPresenceCheck

    data object Failed : UserPresenceCheck
}

/** A missing binding identifies an existing secret sealed before binding metadata was stored. */
class WrappedPresenceSecret(
    val iv: ByteArray,
    val ciphertext: ByteArray,
    val binding: UserPresenceBinding?,
)

interface UserPresenceSecretStore {
    fun save(value: WrappedPresenceSecret)

    fun load(): WrappedPresenceSecret?

    fun clear()
}
