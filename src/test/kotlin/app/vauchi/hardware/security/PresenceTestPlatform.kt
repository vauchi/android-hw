// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import app.vauchi.contract.UserPresenceBinding
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class SoftwarePresenceKeys : UserPresenceKeystore {
    private var key: SecretKey? = null
    var invalidated = false
    var createFailure = false
    var openFailure = false
    var deleteFailure = false
    var deletes = 0
    val bindings = mutableListOf<UserPresenceBinding>()

    override fun newEncryptCipher(binding: UserPresenceBinding): Cipher {
        check(!createFailure) { "native private key path" }
        bindings.add(binding)
        val generated = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        key = generated
        invalidated = false
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, generated) }
    }

    override fun decryptCipher(iv: ByteArray): Cipher? {
        check(!openFailure) { "native private key path" }
        val stored = key ?: return null
        if (invalidated) return null
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, stored, GCMParameterSpec(128, iv))
        }
    }

    override fun delete() {
        check(!deleteFailure) { "native private key path" }
        deletes++
        key = null
    }
}

internal class MemoryPresenceStore : UserPresenceSecretStore {
    private var wrapped: WrappedPresenceSecret? = null
    var refuseSave = false
    var refuseClear = false
    var refuseLoad = false

    override fun save(value: WrappedPresenceSecret) {
        check(!refuseSave) { "native private preference path" }
        wrapped = WrappedPresenceSecret(value.iv.copyOf(), value.ciphertext.copyOf(), value.binding)
    }

    override fun load(): WrappedPresenceSecret? {
        check(!refuseLoad) { "native private preference path" }
        return wrapped?.let { WrappedPresenceSecret(it.iv.copyOf(), it.ciphertext.copyOf(), it.binding) }
    }

    override fun clear() {
        check(!refuseClear) { "native private preference path" }
        wrapped = null
    }
}

internal class PresencePromptDevice : UserPresencePrompt {
    val reasons = mutableListOf<String>()
    val bindings = mutableListOf<UserPresenceBinding?>()
    var next: suspend (Cipher) -> UserPresenceCheck = { UserPresenceCheck.Unlocked(it) }

    override suspend fun authenticate(
        reason: String,
        cipher: Cipher,
        binding: UserPresenceBinding?,
    ): UserPresenceCheck {
        reasons.add(reason)
        bindings.add(binding)
        return next(cipher)
    }
}
