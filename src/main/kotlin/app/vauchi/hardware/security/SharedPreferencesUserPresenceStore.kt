// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.content.Context
import android.util.Base64
import app.vauchi.contract.UserPresenceBinding

class SharedPreferencesUserPresenceStore(
    context: Context,
) : UserPresenceSecretStore {
    private val application = context.applicationContext

    private fun preferences() = application.getSharedPreferences("vauchi_user_presence", Context.MODE_PRIVATE)

    override fun save(value: WrappedPresenceSecret) {
        require(value.iv.size == IV_BYTES && value.ciphertext.size == CIPHERTEXT_BYTES) { "invalid user-presence seal" }
        check(
            preferences()
                .edit()
                .putString(IV, Base64.encodeToString(value.iv, Base64.NO_WRAP))
                .putString(CIPHERTEXT, Base64.encodeToString(value.ciphertext, Base64.NO_WRAP))
                .putString(BINDING, value.binding?.wireValue)
                .commit(),
        ) { "user-presence storage write failed" }
    }

    override fun load(): WrappedPresenceSecret? {
        val snapshot = preferences().all
        val encodedIv = snapshot[IV] as String? ?: return null
        val encodedCiphertext = snapshot[CIPHERTEXT] as String? ?: return null
        val storedBinding = snapshot[BINDING] as String?
        val binding =
            storedBinding?.let { wire ->
                UserPresenceBinding.entries.firstOrNull { it.wireValue == wire } ?: return null
            }
        val iv = decode(encodedIv, IV_BYTES) ?: return null
        val ciphertext = decode(encodedCiphertext, CIPHERTEXT_BYTES) ?: return null
        return WrappedPresenceSecret(iv, ciphertext, binding)
    }

    override fun clear() {
        check(
            preferences()
                .edit()
                .remove(IV)
                .remove(CIPHERTEXT)
                .remove(BINDING)
                .commit(),
        ) {
            "user-presence storage write failed"
        }
    }

    private fun decode(
        encoded: String,
        size: Int,
    ): ByteArray? {
        if (encoded.length != ((size + 2) / 3) * 4) return null
        val bytes =
            try {
                Base64.decode(encoded, Base64.NO_WRAP)
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (bytes.size != size || Base64.encodeToString(bytes, Base64.NO_WRAP) != encoded) return null
        return bytes
    }

    private companion object {
        const val IV = "iv"
        const val CIPHERTEXT = "ciphertext"
        const val BINDING = "binding"
        const val IV_BYTES = 12
        const val CIPHERTEXT_BYTES = 48
    }
}
