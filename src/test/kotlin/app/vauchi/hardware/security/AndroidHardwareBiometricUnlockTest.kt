// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.os.Looper
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: duress_mode.feature, "Biometric unlock with duress"; preserve Core's decision.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class AndroidHardwareBiometricUnlockTest {
    private val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val device = UnlockDialogDevice()
    private val native =
        AndroidBiometricUnlockPort(
            { activity.get() },
            "Unlock",
            "Could not authenticate. Try again.",
            null,
            { _, _ -> device.available },
            device::create,
        )
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private var accept = true

    private fun owner(configured: Boolean = true): AndroidHardwareExecutor =
        AndroidHardwareExecutor(
            activity.get(),
            CameraPort { _, _ -> AutoCloseable {} },
            Executor(Runnable::run),
            biometricUnlock = if (configured) native else null,
            onEvent = {
                events += it
                accept
            },
        ).also(owners::add)

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
        if (!activity.get().isDestroyed) activity.pause().stop().destroy()
    }

    @Test
    fun theCanonicalUnlockCommandUsesTheSharedAsyncEntry() =
        runBlocking {
            val executor = owner()
            assertFalse(executor.execute(Command.RequestBiometricUnlock))
            assertEquals(0, device.infos.size)
            assertTrue(executor.executeAsync(Command.RequestBiometricUnlock))
            assertEquals(listOf(Event.BiometricUnlockSucceeded), events)
            assertEquals(1, device.cancels)
        }

    @Test
    fun missingIntegrationReportsUnavailableWithoutAcquisition() =
        runBlocking {
            assertTrue(owner(configured = false).executeAsync(Command.RequestBiometricUnlock))
            assertEquals(listOf(Event.HardwareUnavailable("biometric")), events)
            assertEquals(0, device.infos.size)
        }

    @Test
    fun nativeDismissalCompletesTheCommandWithoutAnErrorObservation() =
        runBlocking {
            device.next = { it.onAuthenticationError(androidx.biometric.BiometricPrompt.ERROR_USER_CANCELED, "dismissed") }
            assertTrue(owner().executeAsync(Command.RequestBiometricUnlock))
            assertEquals(emptyList<Event>(), events)
            assertEquals(1, device.cancels)
        }

    @Test
    fun closingTheOwnerCancelsTheDialogAndFencesItsCallback() =
        runBlocking {
            device.next = {}
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            executor.close()
            withTimeout(2_000) { pending.join() }
            assertTrue(pending.isCancelled)
            assertEquals(1, device.cancels)
            device.callbacks.single().onAuthenticationSucceeded(androidx.biometric.presenceAuthenticationResult(null))
            assertEquals(emptyList<Event>(), events)
            assertFalse(executor.executeAsync(Command.RequestBiometricUnlock))
        }

    @Test
    fun overlapIsRefusedBeforeAnotherNativePromptIsOpened() =
        runBlocking {
            device.next = {}
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            assertFalse(executor.executeAsync(Command.RequestBiometricUnlock))
            assertEquals(1, device.infos.size)
            assertEquals(emptyList<Event>(), events)
            pending.cancel()
            withTimeout(2_000) { pending.join() }
            assertEquals(1, device.cancels)
        }

    @Test
    fun anAlreadyCanceledCallerCannotAcquireADialog() =
        runBlocking {
            val executor = owner()
            val canceled = Job().also { it.cancel() }
            val pending = async(canceled, start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            withTimeout(2_000) { pending.join() }
            assertTrue(pending.isCancelled)
            assertEquals(0, device.infos.size)
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun eventAdmissionRefusalClosesTheSameOwner() =
        runBlocking {
            accept = false
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            withTimeout(2_000) { pending.join() }
            assertEquals(listOf(Event.BiometricUnlockSucceeded), events)
            assertFalse(executor.execute(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
            assertEquals(1, device.cancels)
        }

    @Test
    fun workerClosureReturnsDialogDisposalToTheMainOwner() =
        runBlocking {
            device.next = {}
            val executor = owner()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            val worker = Executors.newSingleThreadExecutor()
            try {
                worker.submit { executor.close() }.get(10, TimeUnit.SECONDS)
            } finally {
                worker.shutdownNow()
                assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS))
            }
            shadowOf(Looper.getMainLooper()).idle()
            withTimeout(2_000) { pending.join() }
            assertTrue(pending.isCancelled)
            assertEquals(1, device.cancels)
            assertEquals(listOf(true), device.cancellationOnMain)
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun boundHostDestructionCannotPublishAnUnlockObservation() =
        runBlocking {
            device.next = {}
            val executor = owner()
            assertTrue(executor.bindToLifecycle(activity.get().lifecycle))
            val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.executeAsync(Command.RequestBiometricUnlock) }
            activity.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
            withTimeout(2_000) { pending.join() }
            assertEquals(emptyList<Event>(), events)
            assertEquals(1, device.cancels)
            assertFalse(executor.executeAsync(Command.RequestBiometricUnlock))
        }
}
