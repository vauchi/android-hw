// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import app.vauchi.contract.Command
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.Event
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher

class UserPresenceSecretPort(
    private val keys: UserPresenceKeystore,
    private val prompt: UserPresencePrompt,
    private val store: UserPresenceSecretStore,
    private val random: SecureRandom = SecureRandom(),
) {
    private val active = AtomicBoolean()

    suspend fun execute(command: Command): Event? {
        if (command !is Command.CreateUserPresenceSecret && command !is Command.RevealUserPresenceSecret) return null
        currentCoroutineContext().ensureActive()
        if (!active.compareAndSet(false, true)) {
            return Event.HardwareError(error = "user_presence_busy", transport = "user_presence")
        }
        return try {
            when (command) {
                is Command.CreateUserPresenceSecret -> create(command)
                is Command.RevealUserPresenceSecret -> reveal(command)
                else -> null
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            UNAVAILABLE
        } finally {
            active.set(false)
        }
    }

    private suspend fun create(command: Command.CreateUserPresenceSecret): Event {
        store.clear()
        val cipher = keys.newEncryptCipher(command.binding)
        val unlocked =
            when (val check = prompt.authenticate(command.prompt, cipher, command.binding)) {
                is UserPresenceCheck.Unlocked -> check.cipher
                UserPresenceCheck.Cancelled -> return Event.UserPresenceCheckCancelled
                UserPresenceCheck.Failed -> return UNAVAILABLE
            }
        val secret = ByteArray(SECRET_BYTES)
        try {
            random.nextBytes(secret)
            val encrypted = unlocked.doFinal(secret)
            store.save(WrappedPresenceSecret(unlocked.iv.copyOf(), encrypted, command.binding))
            return Event.UserPresenceSecretCreated(ContractBytes.copyOf(secret))
        } finally {
            secret.fill(0)
        }
    }

    private suspend fun reveal(command: Command.RevealUserPresenceSecret): Event {
        val wrapped = store.load() ?: return Event.UserPresenceSecretMissing
        val cipher = keys.decryptCipher(wrapped.iv)
        if (cipher == null) {
            discardStaleSecret(store::clear)
            discardStaleSecret(keys::delete)
            return Event.UserPresenceSecretMissing
        }
        val unlocked =
            when (val check = prompt.authenticate(command.prompt, cipher, wrapped.binding)) {
                is UserPresenceCheck.Unlocked -> check.cipher
                UserPresenceCheck.Cancelled -> return Event.UserPresenceCheckCancelled
                UserPresenceCheck.Failed -> return UNAVAILABLE
            }
        val secret = unlocked.doFinal(wrapped.ciphertext)
        try {
            if (secret.size != SECRET_BYTES) return UNAVAILABLE
            return Event.UserPresenceSecretRevealed(ContractBytes.copyOf(secret))
        } finally {
            secret.fill(0)
        }
    }

    // A missing key stays missing even if native cleanup fails; Core owns recovery (#778).
    private fun discardStaleSecret(remove: () -> Unit) {
        try {
            remove()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The ciphertext cannot be opened once its OS key is gone (#778).
        }
    }

    private companion object {
        const val SECRET_BYTES = 32
        val UNAVAILABLE = Event.HardwareUnavailable("user_presence")
    }
}
