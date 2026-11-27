// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.os.Looper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.biometric.presenceAuthenticationResult
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Event
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// Feature: duress_mode.feature, "Biometric unlock with duress"; native observations only.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class AndroidBiometricUnlockPortTest {
    private val owner = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val device = UnlockDialogDevice()
    private val failure = "Vérification impossible. Réessayez."
    private val port =
        AndroidBiometricUnlockPort(
            { owner.get() },
            "Déverrouiller",
            failure,
            "Texte natif préparé",
            { _, authenticators ->
                device.probes += authenticators
                device.available
            },
            device::create,
        )

    @After
    fun release() {
        if (!owner.get().isDestroyed) owner.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun successUsesTheExistingStrongPolicyAndReturnsOnlyTheCanonicalObservation() =
        runBlocking {
            assertEquals(Event.BiometricUnlockSucceeded, port.unlock())
            val info = device.infos.single()
            val expected = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            assertEquals("Déverrouiller", info.title.toString())
            assertEquals("Texte natif préparé", info.subtitle.toString())
            assertEquals(expected, info.allowedAuthenticators)
            assertEquals(listOf(expected), device.probes)
            assertEquals(1, device.cancels)
        }

    @Test
    fun dismissalIsDistinctFromFailureAndNativeDescriptionsCannotEscape() =
        runBlocking {
            val canceled =
                listOf(BiometricPrompt.ERROR_CANCELED, BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON)
            for (code in canceled + listOf(BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_HW_UNAVAILABLE)) {
                device.next = { it.onAuthenticationError(code, "private native details") }
                assertEquals(if (code in canceled) null else Event.HardwareError(failure, "biometric"), port.unlock())
            }
            assertEquals(5, device.cancels)
        }

    @Test
    fun aRejectedAttemptLeavesTheSamePromptPending() =
        runBlocking {
            device.next = { it.onAuthenticationFailed() }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { port.unlock() }
            assertFalse(pending.isCompleted)
            assertEquals(0, device.cancels)
            device.callbacks.single().onAuthenticationSucceeded(presenceAuthenticationResult(null))
            assertEquals(Event.BiometricUnlockSucceeded, pending.await())
            assertEquals(1, device.infos.size)
            assertEquals(1, device.cancels)
        }

    @Test
    fun callerCancellationClosesTheDialogAndFencesStaleCallbacks() =
        runBlocking {
            device.next = {}
            val pending = async(start = CoroutineStart.UNDISPATCHED) { port.unlock() }
            val stale = device.callbacks.single()
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            assertEquals(1, device.cancels)
            stale.onAuthenticationSucceeded(presenceAuthenticationResult(null))
            stale.onAuthenticationError(BiometricPrompt.ERROR_LOCKOUT, "private late details")
            device.next = { it.onAuthenticationSucceeded(presenceAuthenticationResult(null)) }
            assertEquals(Event.BiometricUnlockSucceeded, port.unlock())
            assertEquals(2, device.cancels)
        }

    @Test
    fun nativeLaunchFailureCancelsAnAlreadyAcquiredDialog() =
        runBlocking {
            device.next = { throw IllegalStateException("private platform state") }
            assertEquals(Event.HardwareError(failure, "biometric"), port.unlock())
            assertEquals(1, device.cancels)
            assertEquals(1, device.infos.size)
        }

    @Test
    fun cleanupFailureCannotReportAuthenticationSuccessOrLeakNativeDetails() =
        runBlocking {
            device.cancelFailure = IllegalStateException("private cleanup state")
            assertEquals(Event.HardwareError(failure, "biometric"), port.unlock())
            assertEquals(1, device.cancels)
        }

    @Test
    fun unavailableAuthenticationDoesNotCreateADialog() =
        runBlocking {
            device.available = BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
            assertEquals(Event.HardwareUnavailable("biometric"), port.unlock())
            assertEquals(emptyList<BiometricPrompt.AuthenticationCallback>(), device.callbacks)
            assertEquals(0, device.cancels)
        }

    @Test
    fun missingOrPausedActivitiesAreUnavailableWithoutNativeProbing() =
        runBlocking {
            val absent = AndroidBiometricUnlockPort({ null }, "Title", failure, null, { _, _ -> error("must not probe") }, device::create)
            assertEquals(Event.HardwareUnavailable("biometric"), absent.unlock())
            owner.pause()
            assertEquals(Event.HardwareUnavailable("biometric"), port.unlock())
            assertEquals(emptyList<Int>(), device.probes)
            assertEquals(emptyList<BiometricPrompt.AuthenticationCallback>(), device.callbacks)
        }

    @Test
    fun destroyingTheActivityReleasesThePendingPrompt() =
        runBlocking {
            device.next = {}
            val pending = async(start = CoroutineStart.UNDISPATCHED) { port.unlock() }
            owner.pause().stop().destroy()
            assertEquals(Event.HardwareUnavailable("biometric"), pending.await())
            assertEquals(1, device.cancels)
            device.callbacks.single().onAuthenticationSucceeded(presenceAuthenticationResult(null))
            assertEquals(Event.HardwareUnavailable("biometric"), port.unlock())
            assertEquals(1, device.infos.size)
        }

    @Test
    fun concurrentDirectCallsCannotOpenTwoNativePrompts() =
        runBlocking {
            device.next = {}
            val pending = async(start = CoroutineStart.UNDISPATCHED) { port.unlock() }
            assertEquals(Event.HardwareUnavailable("biometric"), port.unlock())
            assertEquals(1, device.infos.size)
            device.callbacks.single().onAuthenticationError(BiometricPrompt.ERROR_USER_CANCELED, "dismissed")
            assertEquals(null, pending.await())
            assertEquals(1, device.cancels)
        }

    @Test
    fun cancellationWhileAcquiringTheDialogCannotStartIt() =
        runBlocking {
            val job = Job()
            device.onCreate = { job.cancel() }
            val pending = async(job, start = CoroutineStart.UNDISPATCHED) { port.unlock() }
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(emptyList<BiometricPrompt.PromptInfo>(), device.infos)
            assertEquals(1, device.cancels)
        }

    @Test
    fun duplicateFinalCallbacksCannotProduceASecondOutcome() =
        runBlocking {
            device.next = {
                it.onAuthenticationSucceeded(presenceAuthenticationResult(null))
                it.onAuthenticationError(BiometricPrompt.ERROR_LOCKOUT, "private duplicate")
                it.onAuthenticationSucceeded(presenceAuthenticationResult(null))
            }
            assertEquals(Event.BiometricUnlockSucceeded, port.unlock())
            assertEquals(1, device.cancels)
        }
}

internal class UnlockDialogDevice {
    val callbacks = mutableListOf<BiometricPrompt.AuthenticationCallback>()
    val infos = mutableListOf<BiometricPrompt.PromptInfo>()
    val probes = mutableListOf<Int>()
    var available = BiometricManager.BIOMETRIC_SUCCESS
    var cancels = 0
    val cancellationOnMain = mutableListOf<Boolean>()
    var onCreate: () -> Unit = {}
    var cancelFailure: Exception? = null
    var next: (BiometricPrompt.AuthenticationCallback) -> Unit = { it.onAuthenticationSucceeded(presenceAuthenticationResult(null)) }

    fun create(
        activity: FragmentActivity,
        callback: BiometricPrompt.AuthenticationCallback,
    ): NativeBiometricUnlockDialog {
        callbacks += callback
        onCreate()
        return object : NativeBiometricUnlockDialog {
            override fun authenticate(info: BiometricPrompt.PromptInfo) {
                infos += info
                next(callback)
            }

            override fun cancel() {
                cancellationOnMain += Looper.myLooper() == Looper.getMainLooper()
                cancels++
                cancelFailure?.let { throw it }
            }
        }
    }
}
