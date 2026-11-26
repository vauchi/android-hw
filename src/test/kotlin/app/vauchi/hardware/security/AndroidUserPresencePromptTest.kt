// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.app.Application
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.biometric.presenceAuthenticationResult
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Cipher

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class AndroidUserPresencePromptTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val device = DialogDevice()
    private val prompt = AndroidUserPresencePrompt(context, device::show)

    @Before
    fun installNativeKeys() = AndroidKeystoreDevice.install()

    @After
    fun removeNativeKeys() = AndroidKeystoreDevice.uninstall()

    @Test
    fun suppliedTextAndBindingReachTheNativePromptWithoutTranslationOrFallback() =
        runBlocking {
            for ((binding, authenticators) in listOf(
                UserPresenceBinding.Biometry to BiometricManager.Authenticators.BIOMETRIC_STRONG,
                UserPresenceBinding.DeviceCredential to BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                null to (BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL),
            )) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val result = prompt.authenticate("Core's exact é😀 reason", cipher, binding) as UserPresenceCheck.Unlocked
                assertSame(cipher, result.cipher)
                assertSame(cipher, device.cipher)
                assertEquals("Core's exact é😀 reason", device.info.title.toString())
                assertEquals(authenticators, device.info.allowedAuthenticators)
                assertEquals(
                    if (binding == UserPresenceBinding.Biometry) context.getString(android.R.string.cancel) else "",
                    device.info.negativeButtonText.toString(),
                )
            }
        }

    @Test
    fun successWithoutTheRequestedCryptoObjectNeverUnlocksASecret() =
        runBlocking {
            val requested = SoftwarePresenceKeys().newEncryptCipher(UserPresenceBinding.Biometry)
            val different = SoftwarePresenceKeys().newEncryptCipher(UserPresenceBinding.Biometry)
            for (returned in listOf(null, different)) {
                device.next = { _, callback -> callback.onAuthenticationSucceeded(presenceAuthenticationResult(returned)) }
                assertEquals(UserPresenceCheck.Failed, prompt.authenticate("Core reason", requested, UserPresenceBinding.Biometry))
            }
        }

    @Test
    fun nativeCancellationCodesRemainDistinctFromOtherFailuresWithoutNativeText() =
        runBlocking {
            val cancelled =
                listOf(BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_CANCELED)
            for (code in cancelled + listOf(BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_HW_UNAVAILABLE)) {
                device.next = { _, callback -> callback.onAuthenticationError(code, "private native text") }
                val expected = if (code in cancelled) UserPresenceCheck.Cancelled else UserPresenceCheck.Failed
                assertEquals(expected, prompt.authenticate("Core reason", Cipher.getInstance("AES/GCM/NoPadding"), null))
            }
        }

    @Test
    fun aFailedAttemptKeepsTheSameNativePromptPendingUntilItsFinalOutcome() =
        runBlocking {
            device.next = { _, callback -> callback.onAuthenticationFailed() }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val pending = async(start = CoroutineStart.UNDISPATCHED) { prompt.authenticate("Core reason", cipher, null) }
            assertFalse(pending.isCompleted)
            device.callback.onAuthenticationSucceeded(presenceAuthenticationResult(cipher))
            assertSame(cipher, (pending.await() as UserPresenceCheck.Unlocked).cipher)
            assertEquals(0, device.cancels)
        }

    @Test
    fun coroutineCancellationStopsTheNativeDialogAndLateCallbacksCannotCompleteTheNextRequest() =
        runBlocking {
            device.next = { _, _ -> }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val pending = async(start = CoroutineStart.UNDISPATCHED) { prompt.authenticate("Core reason", cipher, null) }
            val stale = device.callback
            pending.cancelAndJoin()
            assertEquals(1, device.cancels)
            stale.onAuthenticationSucceeded(presenceAuthenticationResult(cipher))
            stale.onAuthenticationError(BiometricPrompt.ERROR_HW_UNAVAILABLE, "late native text")
            assertTrue(pending.isCancelled)
            device.next = { current, callback -> callback.onAuthenticationSucceeded(presenceAuthenticationResult(current)) }
            val nextCipher = Cipher.getInstance("AES/GCM/NoPadding")
            assertSame(nextCipher, (prompt.authenticate("new reason", nextCipher, null) as UserPresenceCheck.Unlocked).cipher)
            assertEquals(1, device.cancels)
        }

    @Test
    fun duplicateNativeCallbacksProduceOnlyTheFirstOutcome() =
        runBlocking {
            device.next = { cipher, callback ->
                callback.onAuthenticationSucceeded(presenceAuthenticationResult(cipher))
                callback.onAuthenticationError(BiometricPrompt.ERROR_HW_UNAVAILABLE, "late native text")
                callback.onAuthenticationSucceeded(presenceAuthenticationResult(cipher))
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            assertSame(cipher, (prompt.authenticate("Core reason", cipher, null) as UserPresenceCheck.Unlocked).cipher)
            assertEquals(0, device.cancels)
        }

    @Test
    fun nativeKeystorePromptAndPreferencesRoundTripAfterBackendRecreation() =
        runBlocking {
            val create = Command.CreateUserPresenceSecret(UserPresenceBinding.DeviceCredential, "Core reason")
            val first = UserPresenceSecretPort(AndroidUserPresenceKeystore(), prompt, SharedPreferencesUserPresenceStore(context))
            val created = first.execute(create) as Event.UserPresenceSecretCreated
            val second = UserPresenceSecretPort(AndroidUserPresenceKeystore(), prompt, SharedPreferencesUserPresenceStore(context))
            val revealed = second.execute(Command.RevealUserPresenceSecret("Core reveal")) as Event.UserPresenceSecretRevealed
            assertEquals(created.secret, revealed.secret)
            assertEquals(32, created.secret.size)
            assertEquals(BiometricManager.Authenticators.DEVICE_CREDENTIAL, device.info.allowedAuthenticators)
            assertEquals(setOf("vauchi_user_presence_key"), AndroidKeystoreDevice.aliases())
        }

    @Test
    fun aNativeDialogLaunchFailureReturnsAnExplicitSanitizedOutcome() =
        runBlocking {
            device.next = { _, _ -> throw IllegalStateException("private native text") }
            val store = SharedPreferencesUserPresenceStore(context)
            val port = UserPresenceSecretPort(AndroidUserPresenceKeystore(), prompt, store)
            assertEquals(
                Event.HardwareUnavailable("user_presence"),
                port.execute(Command.CreateUserPresenceSecret(UserPresenceBinding.Biometry, "Core reason")),
            )
            assertNull(store.load())
        }

    private class DialogDevice {
        lateinit var info: BiometricPrompt.PromptInfo
        lateinit var cipher: Cipher
        lateinit var callback: BiometricPrompt.AuthenticationCallback
        var cancels = 0
        var next: (Cipher, BiometricPrompt.AuthenticationCallback) -> Unit = { cipher, callback ->
            callback.onAuthenticationSucceeded(presenceAuthenticationResult(cipher))
        }

        fun show(
            info: BiometricPrompt.PromptInfo,
            cipher: Cipher,
            callback: BiometricPrompt.AuthenticationCallback,
        ): () -> Unit {
            this.info = info
            this.cipher = cipher
            this.callback = callback
            next(cipher, callback)
            return { cancels++ }
        }
    }
}
