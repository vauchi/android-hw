// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import app.vauchi.hardware.security.AndroidKeystoreDevice
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey

// Feature: storage_key_upgrade.feature; existing preferences/alias compatibility.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class AndroidLegacyBootstrapKeyTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val prefs = context.getSharedPreferences("vauchi_settings", Context.MODE_PRIVATE)

    private fun legacy() = AndroidLegacyBootstrapKey(context)

    @Before fun install() = AndroidKeystoreDevice.install()

    @After fun uninstall() = AndroidKeystoreDevice.uninstall()

    private fun installOldKey(): String {
        AndroidKeystoreDevice.seed(ALIAS)
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(ALIAS, null) as SecretKey
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val blob = Base64.encodeToString(cipher.iv + cipher.doFinal(ByteArray(32) { 7 }), Base64.DEFAULT)
        prefs.edit().putString(PREFERENCE, blob).commit()
        return blob
    }

    @Test
    fun theExistingBase64FrameIsReadWithoutMigratingOrReplacingItsAlias() {
        val blob = installOldKey()
        assertArrayEquals(ByteArray(32) { 7 }, legacy().load())
        assertEquals(blob, prefs.getString(PREFERENCE, null))
        assertEquals(setOf(ALIAS), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun aMissingPreferenceDoesNotGenerateAKey() {
        AndroidKeystoreDevice.seed("unrelated")
        assertEquals(null, legacy().load())
        assertEquals(setOf("unrelated"), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun nativeMigrationKeepsLegacyStateUntilCoreExplicitlyDeletesTheBootstrap() {
        val blob = installOldKey()
        AndroidKeystoreDevice.seed("unrelated")
        val storage = AndroidKeychainStorage(context, legacy())
        assertArrayEquals(ByteArray(32) { 7 }, storage.loadKey("storage_bootstrap"))
        assertEquals(null, storage.loadKey("smk"))
        storage.saveKey("storage_bootstrap", ByteArray(32) { 9 })
        storage.saveKey("smk", ByteArray(32) { 5 })
        assertEquals(blob, prefs.getString(PREFERENCE, null))
        assertArrayEquals(ByteArray(32) { 9 }, storage.loadKey("storage_bootstrap"))
        storage.deleteKey("storage_bootstrap")
        assertFalse(prefs.contains(PREFERENCE))
        assertEquals(null, storage.loadKey("storage_bootstrap"))
        assertArrayEquals(ByteArray(32) { 5 }, storage.loadKey("smk"))
        assertEquals(setOf("vauchi_keychain_key_v2", "unrelated"), AndroidKeystoreDevice.aliases())
        storage.deleteKey("smk")
        assertEquals(setOf("unrelated"), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun aMissingOrInvalidatedLegacyAliasNeverCreatesAReplacement() {
        val blob = installOldKey()
        AndroidKeystoreDevice.invalidated += ALIAS
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { legacy().load() }
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            deleteEntry(ALIAS)
        }
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { legacy().load() }
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        assertEquals(blob, prefs.getString(PREFERENCE, null))
    }

    @Test
    fun tamperedLegacyContentRetainsTheInvalidatedRecoveryClass() {
        val original = Base64.decode(installOldKey(), Base64.DEFAULT)
        original[original.lastIndex] = (original.last().toInt() xor 1).toByte()
        prefs.edit().putString(PREFERENCE, Base64.encodeToString(original, Base64.DEFAULT)).commit()
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { legacy().load() }
        assertEquals(setOf(ALIAS), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun oversizedEncodedInputIsRejectedBeforeDecodingOrAccessingTheAlias() {
        val valid = installOldKey()
        prefs.edit().putString(PREFERENCE, " ".repeat(4096) + valid).commit()
        var accessed = false
        val bounded =
            AndroidLegacyBootstrapKey(prefs, loadKey = {
                accessed = true
                null
            })
        assertThrows(KeychainFailure.OperationFailed::class.java) { bounded.load() }
        assertFalse(accessed)
        assertEquals(setOf(ALIAS), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun nativeAuthenticationAndReadFailuresDoNotLeakDescriptions() {
        val blob = installOldKey()
        val locked = AndroidLegacyBootstrapKey(prefs, loadKey = { throw UserNotAuthenticatedException("private native state") })
        assertThrows(KeychainFailure.AuthenticationRequired::class.java) { locked.load() }
        val broken = AndroidLegacyBootstrapKey(prefs, loadKey = { throw IllegalStateException("private path and key") })
        val error = assertThrows(KeychainFailure.OperationFailed::class.java) { broken.load() }
        assertEquals("Native keychain operation failed", error.message)
        assertEquals(null, error.cause)
        assertEquals(blob, prefs.getString(PREFERENCE, null))
    }

    @Test
    fun failedPreferenceRemovalStillAttemptsCryptographicAliasDeletion() {
        val blob = installOldKey()
        val failing =
            object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val delegate = prefs.edit()
                    return object : SharedPreferences.Editor by delegate {
                        override fun remove(key: String?): SharedPreferences.Editor {
                            delegate.remove(key)
                            return this
                        }

                        override fun commit(): Boolean = false
                    }
                }
            }
        val provider = AndroidLegacyBootstrapKey(failing)
        assertThrows(KeychainFailure.OperationFailed::class.java) { provider.delete() }
        assertEquals(blob, prefs.getString(PREFERENCE, null))
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { legacy().load() }
    }

    private companion object {
        const val ALIAS = "vauchi_storage_key"
        const val PREFERENCE = "encrypted_storage_key"
    }
}
