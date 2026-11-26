// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher

class UserPresenceSecretPortTest {
    private val keys = SoftwarePresenceKeys()
    private val prompt = PresencePromptDevice()
    private val store = MemoryPresenceStore()
    private val port = UserPresenceSecretPort(keys, prompt, store)
    private val create = Command.CreateUserPresenceSecret(UserPresenceBinding.Biometry, "Core's reason")
    private val reveal = Command.RevealUserPresenceSecret("Core's reveal reason")
    private val unavailable = Event.HardwareUnavailable("user_presence")

    @Test
    fun unrelatedCommandsRemainUnhandledWithoutNativeWork() =
        runBlocking {
            assertNull(port.execute(Command.BleStopScanning))
            assertEquals(emptyList<UserPresenceBinding>(), keys.bindings)
            assertEquals(emptyList<String>(), prompt.reasons)
            assertNull(store.load())
        }

    @Test
    fun freshSecretsFollowTheCoreBindingAndOnlyCiphertextPersists() =
        runBlocking {
            val allSecrets = mutableSetOf<List<UByte>>()
            for (binding in UserPresenceBinding.entries) {
                val created = port.execute(Command.CreateUserPresenceSecret(binding, "supplied é😀")) as Event.UserPresenceSecretCreated
                assertEquals(32, created.secret.size)
                assertTrue(allSecrets.add(created.secret))
                val wrapped = store.load()!!
                assertEquals(binding, wrapped.binding)
                assertEquals(12, wrapped.iv.size)
                assertEquals(48, wrapped.ciphertext.size)
                assertFalse(wrapped.ciphertext.take(32).map { it.toUByte() } == created.secret)
                val restored = UserPresenceSecretPort(keys, prompt, store).execute(reveal) as Event.UserPresenceSecretRevealed
                assertEquals(created.secret, restored.secret)
            }
            assertEquals(UserPresenceBinding.entries.flatMap { listOf(it, it) }, prompt.bindings)
            assertEquals(listOf("supplied é😀", reveal.prompt, "supplied é😀", reveal.prompt), prompt.reasons)
        }

    @Test
    fun legacySecretsWithoutABindingKeepTheirOriginalKeyAndPrompt() =
        runBlocking {
            val created = port.execute(create) as Event.UserPresenceSecretCreated
            val wrapped = store.load()!!
            store.save(WrappedPresenceSecret(wrapped.iv, wrapped.ciphertext, null))
            val result = port.execute(reveal) as Event.UserPresenceSecretRevealed
            assertEquals(created.secret, result.secret)
            assertEquals(listOf(UserPresenceBinding.Biometry, null), prompt.bindings)
            assertEquals(listOf(UserPresenceBinding.Biometry), keys.bindings)
        }

    @Test
    fun dismissedAndFailedPromptsReturnExplicitOutcomesWithoutASecret() =
        runBlocking {
            prompt.next = { UserPresenceCheck.Cancelled }
            assertEquals(Event.UserPresenceCheckCancelled, port.execute(create))
            assertNull(store.load())
            prompt.next = { UserPresenceCheck.Failed }
            assertEquals(unavailable, port.execute(create))
            assertNull(store.load())
            prompt.next = { throw IllegalStateException("private native path") }
            assertEquals(unavailable, port.execute(create))
            assertNull(store.load())
        }

    @Test
    fun anUninitializedCipherCannotStandInForOSAuthorization() =
        runBlocking {
            prompt.next = { UserPresenceCheck.Unlocked(Cipher.getInstance("AES/GCM/NoPadding")) }
            assertEquals(unavailable, port.execute(create))
            assertNull(store.load())
        }

    @Test
    fun missingOrInvalidatedKeysAreReportedWithoutRegeneratingOrPrompting() =
        runBlocking {
            assertEquals(Event.UserPresenceSecretMissing, port.execute(reveal))
            assertEquals(emptyList<String>(), prompt.reasons)
            port.execute(create)
            keys.invalidated = true
            assertEquals(Event.UserPresenceSecretMissing, port.execute(reveal))
            assertEquals(listOf(create.prompt), prompt.reasons)
            assertEquals(listOf(UserPresenceBinding.Biometry), keys.bindings)
            assertEquals(1, keys.deletes)
            assertNull(store.load())
        }

    @Test
    fun nativeKeyAndStorageFailuresNeverExposeASecretOrTheirDiagnostics() =
        runBlocking {
            keys.createFailure = true
            assertEquals(unavailable, port.execute(create))
            assertEquals(emptyList<String>(), prompt.reasons)
            keys.createFailure = false
            val created = port.execute(create) as Event.UserPresenceSecretCreated
            keys.openFailure = true
            assertEquals(unavailable, port.execute(reveal))
            keys.openFailure = false
            store.refuseLoad = true
            assertEquals(unavailable, port.execute(reveal))
            store.refuseLoad = false
            val restored = port.execute(reveal) as Event.UserPresenceSecretRevealed
            assertEquals(created.secret, restored.secret)
            store.refuseClear = true
            assertEquals(unavailable, port.execute(create))
            store.refuseClear = false
            assertEquals(created.secret, (port.execute(reveal) as Event.UserPresenceSecretRevealed).secret)
            store.refuseSave = true
            assertEquals(unavailable, port.execute(create))
            assertNull(store.load())
        }

    @Test
    fun tamperedCiphertextNeverProducesASecret() =
        runBlocking {
            port.execute(create)
            val wrapped = store.load()!!
            wrapped.ciphertext[0] = (wrapped.ciphertext[0].toInt() xor 1).toByte()
            store.save(wrapped)
            assertEquals(unavailable, port.execute(reveal))
            assertEquals(0, keys.deletes)
            assertEquals(listOf(UserPresenceBinding.Biometry), keys.bindings)
        }

    @Test
    fun cleanupFailureCannotTurnAnInvalidatedKeyIntoAnUnavailablePresenceCheck() =
        runBlocking {
            for (refuseClear in listOf(true, false)) {
                val nativeKeys = SoftwarePresenceKeys()
                val nativeStore = MemoryPresenceStore()
                val nativePrompt = PresencePromptDevice()
                val nativePort = UserPresenceSecretPort(nativeKeys, nativePrompt, nativeStore)
                nativePort.execute(create)
                nativeKeys.invalidated = true
                nativeKeys.deleteFailure = !refuseClear
                nativeStore.refuseClear = refuseClear
                assertEquals(Event.UserPresenceSecretMissing, nativePort.execute(reveal))
                assertEquals(listOf(UserPresenceBinding.Biometry), nativeKeys.bindings)
                assertEquals(listOf(create.prompt), nativePrompt.reasons)
            }
        }

    @Test
    fun generatedSecretsAreWipedAfterSuccessAndFailedPersistence() =
        runBlocking {
            val random =
                object : SecureRandom() {
                    var generated: ByteArray? = null

                    override fun nextBytes(bytes: ByteArray) {
                        super.nextBytes(bytes)
                        generated = bytes
                    }
                }
            val observed = UserPresenceSecretPort(keys, prompt, store, random)
            val created = observed.execute(create) as Event.UserPresenceSecretCreated
            assertArrayEquals(ByteArray(32), random.generated)
            assertFalse(created.secret.all { it == 0.toUByte() })
            store.refuseSave = true
            assertEquals(unavailable, observed.execute(create))
            assertArrayEquals(ByteArray(32), random.generated)
        }

    @Test
    fun anAlreadyCancelledCallerCannotReplaceAnExistingSecret() =
        runBlocking {
            val original = port.execute(create) as Event.UserPresenceSecretCreated
            val cancelled = Job().also { it.cancel() }
            val pending = async(cancelled, start = CoroutineStart.UNDISPATCHED) { port.execute(create) }
            pending.join()
            assertTrue(pending.isCancelled)
            assertEquals(listOf(UserPresenceBinding.Biometry), keys.bindings)
            assertEquals(original.secret, (port.execute(reveal) as Event.UserPresenceSecretRevealed).secret)
        }

    @Test
    fun concurrentRequestsAreRefusedAndCancellationReleasesNativeOwnership() =
        runBlocking {
            val blocked = CompletableDeferred<UserPresenceCheck>()
            prompt.next = { blocked.await() }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { port.execute(create) }
            assertEquals(Event.HardwareError(error = "user_presence_busy", transport = "user_presence"), port.execute(reveal))
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            assertNull(store.load())
            prompt.next = { UserPresenceCheck.Unlocked(it) }
            val created = port.execute(create) as Event.UserPresenceSecretCreated
            assertEquals(created.secret, (port.execute(reveal) as Event.UserPresenceSecretRevealed).secret)
        }
}
