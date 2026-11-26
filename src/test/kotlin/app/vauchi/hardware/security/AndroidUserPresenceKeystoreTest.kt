// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.security.keystore.KeyProperties
import app.vauchi.contract.UserPresenceBinding
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class AndroidUserPresenceKeystoreTest {
    private val alias = "vauchi_user_presence_key"

    @Before
    fun installNativeKeystore() = AndroidKeystoreDevice.install()

    @After
    fun removeNativeKeystore() = AndroidKeystoreDevice.uninstall()

    @Test
    fun biometricKeysRequirePerUseStrongBiometryAndInvalidateOnEnrollmentChanges() {
        val cipher = AndroidUserPresenceKeystore().newEncryptCipher(UserPresenceBinding.Biometry)
        val spec = AndroidKeystoreDevice.specs.getValue(alias)
        assertEquals(alias, spec.keystoreAlias)
        assertEquals(256, spec.keySize)
        assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, spec.purposes)
        assertArrayEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), spec.blockModes)
        assertArrayEquals(arrayOf(KeyProperties.ENCRYPTION_PADDING_NONE), spec.encryptionPaddings)
        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(0, spec.userAuthenticationValidityDurationSeconds)
        assertEquals(KeyProperties.AUTH_BIOMETRIC_STRONG, spec.userAuthenticationType)
        assertTrue(spec.isInvalidatedByBiometricEnrollment)
        assertEquals(12, cipher.iv.size)
        assertEquals(48, cipher.doFinal(ByteArray(32)).size)
    }

    @Test
    fun credentialKeysRequireOnlyTheSuppliedCredentialBinding() {
        AndroidUserPresenceKeystore().newEncryptCipher(UserPresenceBinding.DeviceCredential)
        val spec = AndroidKeystoreDevice.specs.getValue(alias)
        assertEquals(KeyProperties.AUTH_DEVICE_CREDENTIAL, spec.userAuthenticationType)
        assertEquals(0, spec.userAuthenticationValidityDurationSeconds)
        assertFalse(spec.isInvalidatedByBiometricEnrollment)
        assertTrue(spec.isUserAuthenticationRequired)
    }

    @Test
    fun aRecreatedBackendOpensTheExistingAliasWithoutReplacingItsKey() {
        val original = AndroidUserPresenceKeystore().newEncryptCipher(UserPresenceBinding.Biometry)
        val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        val wrapped = original.doFinal(secret)
        val restored = AndroidUserPresenceKeystore().decryptCipher(original.iv)!!
        assertArrayEquals(secret, restored.doFinal(wrapped))
        assertEquals(setOf(alias), AndroidKeystoreDevice.aliases())
        assertEquals(setOf(alias), AndroidKeystoreDevice.specs.keys)
    }

    @Test
    fun deletingTheOwnedAliasIsIdempotentAndPreservesUnrelatedKeys() {
        AndroidKeystoreDevice.seed("unrelated-native-key")
        val keys = AndroidUserPresenceKeystore()
        val cipher = keys.newEncryptCipher(UserPresenceBinding.Biometry)
        keys.delete()
        keys.delete()
        assertEquals(setOf("unrelated-native-key"), AndroidKeystoreDevice.aliases())
        assertNull(keys.decryptCipher(cipher.iv))
    }

    @Test
    fun anInvalidatedKeyIsMissingAndIsNeverSilentlyRegenerated() {
        val keys = AndroidUserPresenceKeystore()
        val cipher = keys.newEncryptCipher(UserPresenceBinding.Biometry)
        AndroidKeystoreDevice.invalidated.add(alias)
        assertNull(keys.decryptCipher(cipher.iv))
        assertEquals(setOf(alias), AndroidKeystoreDevice.aliases())
        assertTrue(alias in AndroidKeystoreDevice.invalidated)
    }
}
