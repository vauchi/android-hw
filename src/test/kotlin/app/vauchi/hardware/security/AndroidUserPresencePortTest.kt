// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Build
import androidx.fragment.app.FragmentActivity
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.security.Security

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 35])
class AndroidUserPresencePortTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val create = Command.CreateUserPresenceSecret(UserPresenceBinding.Biometry, "Core reason")
    private val reveal = Command.RevealUserPresenceSecret("Core reveal")

    @Before
    fun installNativeKeys() = AndroidKeystoreDevice.install()

    @After
    fun removeNativeKeys() = AndroidKeystoreDevice.uninstall()

    @Test
    fun unsupportedOrMissingHostsDoNotAcquireKeysOrPrompt() =
        runBlocking {
            val port = AndroidUserPresencePort(context) { null }
            assertNull(port.execute(Command.BleStopScanning))
            assertEquals(Event.HardwareUnavailable("user_presence"), port.execute(create))
            assertEquals(Event.HardwareUnavailable("user_presence"), port.execute(reveal))
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }

    @Test
    fun failedHostLookupReturnsAPayloadFreeNativeOutcome() =
        runBlocking {
            val port = AndroidUserPresencePort(context) { throw SecurityException("private Activity details") }
            assertEquals(Event.HardwareUnavailable("user_presence"), port.execute(reveal))
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }

    @Test
    fun anAlreadyCancelledCallerDoesNotQueryTheActivityOrAcquireNativeKeys() =
        runBlocking {
            var lookups = 0
            val port =
                AndroidUserPresencePort(context) {
                    lookups++
                    null
                }
            val cancelled = Job().also { it.cancel() }
            val pending = async(cancelled, start = CoroutineStart.UNDISPATCHED) { port.execute(reveal) }
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(0, lookups)
            assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        }

    @Test
    fun capabilityUsesNativeAuthenticationAndKeystoreAvailabilityWithoutCreatingASecret() {
        val port = AndroidUserPresencePort(context) { null }
        if (Build.VERSION.SDK_INT < 30) {
            assertFalse(port.canSealUserPresence())
        } else {
            enrollment(true)
            assertTrue(port.canSealUserPresence())
            enrollment(false)
            assertFalse(port.canSealUserPresence())
            enrollment(true)
            Security.removeProvider("AndroidKeyStore")
            assertFalse(port.canSealUserPresence())
        }
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
    }

    @Test
    @Config(sdk = [30, 35])
    fun existingNativeSecretSurvivesARecreatedPortAndActivityReplacement() =
        runBlocking {
            enrollment(true)
            val first = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            val second = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            var owner = first.get()
            val hosts = mutableListOf<FragmentActivity>()
            val prompt = PresencePromptDevice()
            val port =
                AndroidUserPresencePort(context, { owner }) { host ->
                    hosts.add(host)
                    prompt
                }
            try {
                val created = port.execute(create) as Event.UserPresenceSecretCreated
                owner = second.get()
                val recreated =
                    AndroidUserPresencePort(context, { owner }) { host ->
                        hosts.add(host)
                        prompt
                    }
                val restored = recreated.execute(reveal) as Event.UserPresenceSecretRevealed
                assertEquals(created.secret, restored.secret)
                assertEquals(32, restored.secret.size)
                assertEquals(listOf(first.get(), second.get()), hosts)
                assertEquals(listOf(create.prompt, reveal.prompt), prompt.reasons)
                assertEquals(setOf("vauchi_user_presence_key"), AndroidKeystoreDevice.aliases())
            } finally {
                first.pause().stop().destroy()
                second.pause().stop().destroy()
            }
        }

    @Test
    @Config(sdk = [30, 35])
    fun unenrolledNativeHardwareReportsUnavailableWithoutStartingThePrompt() =
        runBlocking {
            enrollment(false)
            val owner = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            var prompts = 0
            val port =
                AndroidUserPresencePort(context, { owner.get() }) {
                    prompts++
                    PresencePromptDevice()
                }
            try {
                assertEquals(Event.HardwareUnavailable("user_presence"), port.execute(create))
                assertEquals(0, prompts)
                assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
            } finally {
                owner.pause().stop().destroy()
            }
        }

    private fun enrollment(available: Boolean) {
        shadowOf(context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(available)
        val biometrics = context.getSystemService(Context.BIOMETRIC_SERVICE) as BiometricManager
        Shadow.extract<ShadowBiometricManager>(biometrics).setCanAuthenticate(available)
    }
}
