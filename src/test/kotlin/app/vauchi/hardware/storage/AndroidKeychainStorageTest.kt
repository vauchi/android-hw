// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import android.os.Build
import android.security.keystore.KeyProperties
import androidx.test.core.app.ApplicationProvider
import app.vauchi.hardware.security.AndroidKeystoreDevice
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// Feature: storage_key_upgrade.feature; existing keychain and shred compatibility.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class AndroidKeychainStorageTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val legacy = LegacyKeyDevice()

    private fun storage(required: Boolean = true) = AndroidKeychainStorage(context, legacy, requireUserAuth = required)

    private fun file(name: String) = File(context.filesDir, "keychain/$name")

    @Before fun install() = AndroidKeystoreDevice.install()

    @After fun uninstall() = AndroidKeystoreDevice.uninstall()

    @Test
    fun keysSurviveNativeBackendRecreationWithoutChangingCallerBytes() {
        val bytes = ByteArray(32) { it.toByte() }
        storage().saveKey("smk", bytes)
        assertArrayEquals(ByteArray(32) { it.toByte() }, bytes)
        bytes.fill(99)
        assertArrayEquals(ByteArray(32) { it.toByte() }, storage().loadKey("smk"))
        assertEquals(60, file("smk").length().toInt())
        assertEquals(setOf(MASTER), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun existingIvCiphertextTagFilesRemainReadableInBothDirections() {
        AndroidKeystoreDevice.seed(MASTER)
        file("smk").parentFile!!.mkdirs()
        val before = ByteArray(32) { 7 }
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding")
        encrypt.init(Cipher.ENCRYPT_MODE, master())
        file("smk").writeBytes(encrypt.iv + encrypt.doFinal(before))
        assertArrayEquals(before, storage().loadKey("smk"))

        val after = ByteArray(32) { 9 }
        storage().saveKey("smk", after)
        val stored = file("smk").readBytes()
        val decrypt = Cipher.getInstance("AES/GCM/NoPadding")
        decrypt.init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, stored.copyOfRange(0, 12)))
        assertArrayEquals(after, decrypt.doFinal(stored.copyOfRange(12, stored.size)))
    }

    @Test
    fun newWrappingKeysRetainTheExistingAuthenticationPolicy() {
        storage().saveKey("smk", ByteArray(32) { 1 })
        val spec = AndroidKeystoreDevice.specs.getValue(MASTER)
        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(256, spec.keySize)
        assertEquals(300, spec.userAuthenticationValidityDurationSeconds)
        assertEquals(listOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes.toList())
        assertEquals(listOf(KeyProperties.ENCRYPTION_PADDING_NONE), spec.encryptionPaddings.toList())
        if (Build.VERSION.SDK_INT >= 30) {
            assertEquals(KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG, spec.userAuthenticationType)
        }
    }

    @Test
    fun explicitDebugPolicyDoesNotRotateAnExistingAliasOnTheNextOpen() {
        storage(required = false).saveKey("smk", ByteArray(32) { 3 })
        assertFalse(AndroidKeystoreDevice.specs.getValue(MASTER).isUserAuthenticationRequired)
        storage(required = true).saveKey("storage_bootstrap", ByteArray(32) { 4 })
        assertArrayEquals(ByteArray(32) { 3 }, storage().loadKey("smk"))
        assertFalse(AndroidKeystoreDevice.specs.getValue(MASTER).isUserAuthenticationRequired)
    }

    @Test
    fun theEarlierUnusedUnboundAliasIsRemovedWithoutTouchingOtherAliases() {
        AndroidKeystoreDevice.seed("vauchi_keychain_key")
        AndroidKeystoreDevice.seed("unrelated")
        storage().saveKey("smk", ByteArray(32) { 1 })
        assertEquals(setOf(MASTER, "unrelated"), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun onlyTheBootstrapNameFallsBackAndReturnedBytesAreOwnedByTheCaller() {
        legacy.value = ByteArray(32) { 7 }
        assertEquals(null, storage().loadKey("smk"))
        assertEquals(null, storage().loadKey("brk"))
        val loaded = storage().loadKey("storage_bootstrap")!!
        assertArrayEquals(ByteArray(32) { 7 }, loaded)
        loaded.fill(0)
        assertArrayEquals(ByteArray(32) { 7 }, legacy.value)
        storage().saveKey("storage_bootstrap", ByteArray(32) { 9 })
        assertArrayEquals(ByteArray(32) { 9 }, storage().loadKey("storage_bootstrap"))
        assertArrayEquals(ByteArray(32) { 7 }, legacy.value)
    }

    @Test
    fun deletingTheBootstrapAndSmkKeepsBrkUntilItsExplicitDeletion() {
        legacy.value = ByteArray(32) { 7 }
        AndroidKeystoreDevice.seed("unrelated")
        val store = storage()
        for (name in listOf("smk", "storage_bootstrap", "brk")) store.saveKey(name, ByteArray(32) { 5 })
        store.deleteKey("storage_bootstrap")
        assertEquals(null, legacy.value)
        assertArrayEquals(ByteArray(32) { 5 }, store.loadKey("smk"))
        store.deleteKey("smk")
        assertArrayEquals(ByteArray(32) { 5 }, store.loadKey("brk"))
        assertEquals(setOf(MASTER, "unrelated"), AndroidKeystoreDevice.aliases())
        store.deleteKey("brk")
        assertEquals(setOf("unrelated"), AndroidKeystoreDevice.aliases())
        assertEquals(emptyList<String>(), file("smk").parentFile!!.list()!!.toList())
        store.deleteKey("brk")
        assertEquals(setOf("unrelated"), AndroidKeystoreDevice.aliases())
    }

    @Test
    fun aRestoredPreShredFileCannotRecreateItsDeletedWrappingKey() {
        val store = storage()
        store.saveKey("smk", ByteArray(32) { 8 })
        val snapshot = file("smk").readBytes()
        store.deleteKey("smk")
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        file("smk").writeBytes(snapshot)
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { storage().loadKey("smk") }
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        assertArrayEquals(snapshot, file("smk").readBytes())
    }

    @Test
    fun tamperingAndNativeInvalidationRetainTheirRecoveryClass() {
        storage().saveKey("smk", ByteArray(32) { 1 })
        val bytes = file("smk").readBytes()
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        file("smk").writeBytes(bytes)
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { storage().loadKey("smk") }
        AndroidKeystoreDevice.invalidated += MASTER
        assertThrows(KeychainFailure.KeyInvalidated::class.java) { storage().saveKey("smk", ByteArray(32)) }
        assertArrayEquals(bytes, file("smk").readBytes())
    }

    @Test
    fun legacyAuthenticationAndInvalidationAreTypedWithoutNativeDescriptions() {
        for (expected in listOf(KeychainFailure.AuthenticationRequired(), KeychainFailure.KeyInvalidated())) {
            legacy.failure = expected
            val actual = assertThrows(expected.javaClass) { storage().loadKey("storage_bootstrap") }
            assertEquals(expected.javaClass, actual.javaClass)
            assertEquals(null, actual.cause)
        }
        legacy.failure = IllegalStateException("private key material and path")
        val failure = assertThrows(KeychainFailure.OperationFailed::class.java) { storage().loadKey("storage_bootstrap") }
        assertEquals("Native keychain operation failed", failure.message)
        assertEquals(null, failure.cause)
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    private fun master(): SecretKey = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(MASTER, null) as SecretKey

    private companion object {
        const val MASTER = "vauchi_keychain_key_v2"
    }
}

internal class LegacyKeyDevice : LegacyBootstrapKey {
    var value: ByteArray? = null
    var failure: Exception? = null
    var deleteFailure: Exception? = null

    override fun load(): ByteArray? {
        failure?.let { throw it }
        return value
    }

    override fun delete() {
        deleteFailure?.let { throw it }
        value = null
    }
}
