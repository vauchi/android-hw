// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import app.vauchi.contract.UserPresenceBinding
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RequiresApi(Build.VERSION_CODES.R)
class AndroidUserPresenceKeystore : UserPresenceKeystore {
    private val store = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun newEncryptCipher(binding: UserPresenceBinding): Cipher {
        val authenticators =
            when (binding) {
                UserPresenceBinding.Biometry -> KeyProperties.AUTH_BIOMETRIC_STRONG
                UserPresenceBinding.DeviceCredential -> KeyProperties.AUTH_DEVICE_CREDENTIAL
            }
        delete()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0, authenticators)
                .setInvalidatedByBiometricEnrollment(binding == UserPresenceBinding.Biometry)
                .build(),
        )
        return Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, generator.generateKey()) }
    }

    override fun decryptCipher(iv: ByteArray): Cipher? =
        try {
            val key = store.getKey(ALIAS, null) as? SecretKey
            key?.let {
                Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, it, GCMParameterSpec(128, iv)) }
            }
        } catch (_: KeyPermanentlyInvalidatedException) {
            null
        }

    override fun delete() {
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "vauchi_user_presence_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
