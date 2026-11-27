// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal interface StorageWrappingKey {
    fun forWrite(): SecretKey

    fun forRead(): SecretKey?

    fun delete()
}

internal class AndroidStorageWrappingKey(
    private val requireUserAuth: Boolean,
) : StorageWrappingKey {
    override fun forRead(): SecretKey? {
        val store = open()
        val entry = store.getEntry(ALIAS, null)
        if (entry != null && entry !is KeyStore.SecretKeyEntry) throw KeychainFailure.KeyInvalidated()
        return (entry as? KeyStore.SecretKeyEntry)?.secretKey
    }

    override fun forWrite(): SecretKey {
        forRead()?.let { return it }
        val spec =
            KeyGenParameterSpec
                .Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(requireUserAuth)
                .apply {
                    if (requireUserAuth && Build.VERSION.SDK_INT >= 30) {
                        setUserAuthenticationParameters(300, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG)
                    } else if (requireUserAuth) {
                        @Suppress("DEPRECATION")
                        setUserAuthenticationValidityDurationSeconds(300)
                    }
                }.build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    override fun delete() {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(ALIAS)) store.deleteEntry(ALIAS)
    }

    private fun open(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (containsAlias("vauchi_keychain_key")) deleteEntry("vauchi_keychain_key")
        }

    private companion object {
        const val ALIAS = "vauchi_keychain_key_v2"
    }
}
