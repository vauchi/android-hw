// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Reads the pre-keychain storage key; Core decides when migration and deletion occur. */
class AndroidLegacyBootstrapKey internal constructor(
    private val prefs: SharedPreferences,
    private val maximumEncodedCharacters: Int = 4096,
    private val loadKey: () -> SecretKey? = ::existingLegacyKey,
    private val deleteKey: () -> Unit = ::deleteLegacyKey,
) : LegacyBootstrapKey {
    constructor(context: Context, maximumEncodedCharacters: Int = 4096) : this(
        context.getSharedPreferences("vauchi_settings", Context.MODE_PRIVATE),
        maximumEncodedCharacters,
    )

    init {
        require(maximumEncodedCharacters > 0) { "Invalid legacy key budget" }
    }

    override fun load(): ByteArray? =
        nativeKeychainOperation {
            val blob = prefs.getString(PREFERENCE, null) ?: return@nativeKeychainOperation null
            if (blob.length > maximumEncodedCharacters) throw KeychainFailure.OperationFailed()
            val data = Base64.decode(blob, Base64.DEFAULT)
            if (data.size != 60) throw KeychainFailure.OperationFailed()
            val master = loadKey() ?: throw KeychainFailure.KeyInvalidated()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, data.copyOfRange(0, 12)))
            cipher.doFinal(data, 12, data.size - 12)
        }

    override fun delete(): Unit =
        nativeKeychainOperation {
            var failure: KeychainFailure? = null
            try {
                nativeKeychainOperation {
                    if (!prefs.edit().remove(PREFERENCE).commit()) throw KeychainFailure.OperationFailed()
                }
            } catch (error: KeychainFailure) {
                failure = error
            }
            try {
                nativeKeychainOperation(deleteKey)
            } catch (error: KeychainFailure) {
                if (failure == null) failure = error
            }
            failure?.let { throw it }
        }

    private companion object {
        const val PREFERENCE = "encrypted_storage_key"
    }
}

private fun existingLegacyKey(): SecretKey? {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    return (store.getEntry("vauchi_storage_key", null) as? KeyStore.SecretKeyEntry)?.secretKey
}

private fun deleteLegacyKey() {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (store.containsAlias("vauchi_storage_key")) store.deleteEntry("vauchi_storage_key")
}
