// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class UserPresenceCryptographyTest {
    private val keys = SoftwarePresenceKeys()
    private val prompt = PresencePromptDevice()
    private val store = MemoryPresenceStore()
    private val port = UserPresenceSecretPort(keys, prompt, store)
    private val create = Command.CreateUserPresenceSecret(UserPresenceBinding.Biometry, "Core reason")
    private val reveal = Command.RevealUserPresenceSecret("Core reveal")
    private val unavailable = Event.HardwareUnavailable("user_presence")

    @Test
    fun everyCiphertextTagAndIvByteIsAuthenticatedBeforeReturningAnySecret() =
        runBlocking {
            val created = port.execute(create) as Event.UserPresenceSecretCreated
            val original = store.load()!!
            for (index in original.ciphertext.indices) {
                val changed = original.ciphertext.copyOf()
                changed[index] = (changed[index].toInt() xor 1).toByte()
                store.save(WrappedPresenceSecret(original.iv, changed, original.binding))
                assertEquals(unavailable, port.execute(reveal))
            }
            for (index in original.iv.indices) {
                val changed = original.iv.copyOf()
                changed[index] = (changed[index].toInt() xor 1).toByte()
                store.save(WrappedPresenceSecret(changed, original.ciphertext, original.binding))
                assertEquals(unavailable, port.execute(reveal))
            }
            store.save(original)
            assertEquals(created.secret, (port.execute(reveal) as Event.UserPresenceSecretRevealed).secret)
            assertEquals(listOf(UserPresenceBinding.Biometry), keys.bindings)
        }

    @Test
    fun aSealFromThePreviousKeyCannotBeReplayedAfterAnExplicitReplacement() =
        runBlocking {
            port.execute(create)
            val previous = store.load()!!
            val current = port.execute(create) as Event.UserPresenceSecretCreated
            val currentSeal = store.load()!!
            store.save(previous)
            assertEquals(unavailable, port.execute(reveal))
            assertEquals(List(2) { UserPresenceBinding.Biometry }, keys.bindings)
            store.save(currentSeal)
            assertEquals(current.secret, (port.execute(reveal) as Event.UserPresenceSecretRevealed).secret)
        }

    @Test
    fun validEncryptionOfTheWrongPlaintextLengthCannotBecomeAContractSecret() =
        runBlocking {
            for (size in listOf(0, 1, 31, 33, 64)) {
                val cipher = keys.newEncryptCipher(UserPresenceBinding.Biometry)
                val ciphertext = cipher.doFinal(ByteArray(size) { 7 })
                store.save(WrappedPresenceSecret(cipher.iv, ciphertext, UserPresenceBinding.Biometry))
                assertEquals(unavailable, port.execute(reveal))
            }
            assertEquals(List(5) { UserPresenceBinding.Biometry }, keys.bindings)
        }
}
