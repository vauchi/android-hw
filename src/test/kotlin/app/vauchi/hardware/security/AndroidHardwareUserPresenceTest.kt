// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Build
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import java.util.concurrent.Executor
import javax.crypto.Cipher
import kotlin.coroutines.resume

// Feature: security.feature @auth
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class AndroidHardwareUserPresenceTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val prompt = PresencePromptDevice()
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private val create = Command.CreateUserPresenceSecret(UserPresenceBinding.Biometry, "Core prepared reason")

    @Before
    fun prepareNativeSecurity() {
        AndroidKeystoreDevice.install()
        if (Build.VERSION.SDK_INT < 30) return
        shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(true)
        Shadow
            .extract<ShadowBiometricManager>(application.getSystemService(Context.BIOMETRIC_SERVICE) as BiometricManager)
            .setCanAuthenticate(true)
    }

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
        activity.pause().stop().destroy()
        AndroidKeystoreDevice.uninstall()
    }

    private fun owner(
        configured: Boolean = true,
        unlock: AndroidBiometricUnlockPort? = null,
    ): AndroidHardwareExecutor {
        val native = if (configured) AndroidUserPresencePort(application, { activity.get() }) { prompt } else null
        return AndroidHardwareExecutor(
            application,
            CameraPort { _, _ -> AutoCloseable {} },
            Executor(Runnable::run),
            userPresence = native,
            biometricUnlock = unlock,
            onEvent = events::add,
        ).also(owners::add)
    }

    @Test
    fun preparedAuthenticationUsesRealSealingAndSurvivesOwnerRecreation() =
        runBlocking {
            val first = owner()
            assertTrue(first.executeAsync(create))
            val created = events.single() as Event.UserPresenceSecretCreated
            first.close()
            val next = owner()
            assertTrue(next.executeAsync(Command.RevealUserPresenceSecret("Core reveal reason")))
            val revealed = events.last() as Event.UserPresenceSecretRevealed
            assertEquals(32, created.secret.size)
            assertEquals(created.secret, revealed.secret)
            assertEquals(listOf(create.prompt, "Core reveal reason"), prompt.reasons)
        }

    @Test
    fun closingOwnerCancelsPendingNativePromptAndFencesLateCompletion() =
        runBlocking {
            lateinit var held: CancellableContinuation<UserPresenceCheck>
            lateinit var cipher: Cipher
            prompt.next = { prepared ->
                cipher = prepared
                suspendCancellableCoroutine { held = it }
            }
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(create) }
            assertTrue(held.isActive)
            executor.close()
            withTimeout(2_000) { pending.join() }
            assertTrue(pending.isCancelled)
            assertTrue(held.isCancelled)
            held.resume(UserPresenceCheck.Unlocked(cipher))
            assertEquals(emptyList<Event>(), events)
            assertFalse(executor.executeAsync(create))
        }

    @Test
    fun callerCancellationReleasesTheAuthenticationSlotForANewCommand() =
        runBlocking {
            lateinit var held: CancellableContinuation<UserPresenceCheck>
            prompt.next = { suspendCancellableCoroutine { held = it } }
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(create) }
            pending.cancel()
            withTimeout(2_000) { pending.join() }
            assertTrue(held.isCancelled)
            assertEquals(emptyList<Event>(), events)
            prompt.next = { UserPresenceCheck.Unlocked(it) }
            assertTrue(executor.executeAsync(create))
            assertTrue(events.single() is Event.UserPresenceSecretCreated)
        }

    @Test
    fun overlappingAuthenticationDoesNotAcquireAnotherNativePrompt() =
        runBlocking {
            prompt.next = { suspendCancellableCoroutine { } }
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(create) }
            assertFalse(executor.executeAsync(Command.RevealUserPresenceSecret("second reason")))
            assertEquals(listOf(create.prompt), prompt.reasons)
            pending.cancel()
            withTimeout(2_000) { pending.join() }
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun anAlreadyCancelledCallerCannotAcquireASecret() =
        runBlocking {
            val executor = owner()
            val cancelled = Job().also { it.cancel() }
            val pending = async(cancelled, start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(create) }
            withTimeout(2_000) { pending.join() }
            assertTrue(pending.isCancelled)
            assertEquals(emptyList<String>(), prompt.reasons)
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun missingActivityIntegrationReportsUnavailableWithoutNativeAcquisition() =
        runBlocking {
            assertTrue(owner(configured = false).executeAsync(create))
            assertEquals(listOf(Event.HardwareUnavailable("user_presence")), events)
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }

    @Test
    fun theAsyncEntryPointAlsoExecutesOrdinaryPreparedCommands() =
        runBlocking {
            assertTrue(owner().executeAsync(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(Event.WakeupFired), events)
        }

    @Test
    fun aPendingSecretOperationRefusesStorageUnlockWithoutAnotherPrompt() =
        runBlocking {
            prompt.next = { suspendCancellableCoroutine { } }
            val device = UnlockDialogDevice()
            val unlock =
                AndroidBiometricUnlockPort(
                    { activity.get() },
                    "Unlock",
                    "Try again.",
                    null,
                    { _, _ -> androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS },
                    device::create,
                )
            val executor = owner(unlock = unlock)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(create) }
            assertFalse(executor.executeAsync(Command.RequestBiometricUnlock))
            assertEquals(0, device.infos.size)
            assertEquals(listOf(create.prompt), prompt.reasons)
            pending.cancel()
            withTimeout(2_000) { pending.join() }
            assertTrue(executor.executeAsync(Command.RequestBiometricUnlock))
            assertEquals(listOf(Event.BiometricUnlockSucceeded), events)
        }

    @Test
    fun aPendingUnlockRefusesSecretAcquisitionBeforeCreatingAKey() =
        runBlocking {
            val device = UnlockDialogDevice().also { it.next = {} }
            val unlock =
                AndroidBiometricUnlockPort(
                    { activity.get() },
                    "Unlock",
                    "Try again.",
                    null,
                    { _, _ -> androidx.biometric.BiometricManager.BIOMETRIC_SUCCESS },
                    device::create,
                )
            val executor = owner(unlock = unlock)
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            assertFalse(executor.executeAsync(create))
            assertEquals(emptyList<String>(), prompt.reasons)
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
            pending.cancel()
            withTimeout(2_000) { pending.join() }
            assertEquals(emptyList<Event>(), events)
            assertEquals(1, device.cancels)
        }

    @Test
    @Config(sdk = [26])
    fun olderAndroidRefusesSealingBeforeAcquiringAPromptOrSecret() =
        runBlocking {
            assertTrue(owner().executeAsync(create))
            assertEquals(listOf(Event.HardwareUnavailable("user_presence")), events)
            assertEquals(emptyList<String>(), prompt.reasons)
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }
}
