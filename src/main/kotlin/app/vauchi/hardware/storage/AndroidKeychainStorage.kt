// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** Native storage behind Core's callback adapter; whole operations share the app process's alias guard. */
class AndroidKeychainStorage internal constructor(
    private val files: KeychainFiles,
    private val wrappingKey: StorageWrappingKey,
    private val legacy: LegacyBootstrapKey,
    private val maximumKeyBytes: Int,
) {
    constructor(
        context: Context,
        legacy: LegacyBootstrapKey,
        requireUserAuth: Boolean = true,
        maximumKeyBytes: Int = 65536,
    ) : this(NativeKeychainFiles(context, frameLimit(maximumKeyBytes)), AndroidStorageWrappingKey(requireUserAuth), legacy, maximumKeyBytes)

    init {
        frameLimit(maximumKeyBytes)
    }

    fun saveKey(
        name: String,
        key: ByteArray,
    ): Unit =
        nativeKeychainOperation {
            files.validate(name)
            if (key.size > maximumKeyBytes) throw KeychainFailure.OperationFailed()
            val owned = key.copyOf()
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, wrappingKey.forWrite())
                val iv = cipher.iv
                if (iv.size != 12) throw KeychainFailure.OperationFailed()
                files.write(name, iv + cipher.doFinal(owned))
            } finally {
                owned.fill(0)
            }
        }

    fun loadKey(name: String): ByteArray? =
        nativeKeychainOperation {
            files.validate(name)
            val data = files.read(name)
            if (data == null) {
                val old = if (name == "storage_bootstrap") legacy.load() else null
                if (old != null && old.size > maximumKeyBytes) throw KeychainFailure.OperationFailed()
                return@nativeKeychainOperation old?.copyOf()
            }
            if (data.size !in 28..frameLimit(maximumKeyBytes)) throw KeychainFailure.OperationFailed()
            val master = wrappingKey.forRead() ?: throw KeychainFailure.KeyInvalidated()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, master, GCMParameterSpec(128, data.copyOfRange(0, 12)))
            cipher.doFinal(data, 12, data.size - 12)
        }

    fun deleteKey(name: String): Unit =
        nativeKeychainOperation {
            files.validate(name)
            var failure: KeychainFailure? = null

            fun attempt(action: () -> Unit) {
                try {
                    nativeKeychainOperation(action)
                } catch (error: KeychainFailure) {
                    if (failure == null) failure = error
                }
            }
            attempt { files.delete(name) }
            if (name == "storage_bootstrap") attempt { legacy.delete() }
            attempt { if (files.isEmpty()) wrappingKey.delete() }
            failure?.let { throw it }
        }
}

internal fun frameLimit(maximumKeyBytes: Int): Int {
    require(maximumKeyBytes in 1..Int.MAX_VALUE - 29) { "Invalid native key budget" }
    return maximumKeyBytes + 28
}

// Shared aliases require one guard per process so deletion cannot overtake a staged save (#773).
private val keychainGuard = Any()

internal fun <T> nativeKeychainOperation(action: () -> T): T =
    synchronized(keychainGuard) {
        try {
            action()
        } catch (failure: KeychainFailure) {
            throw failure
        } catch (_: UserNotAuthenticatedException) {
            throw KeychainFailure.AuthenticationRequired()
        } catch (_: KeyPermanentlyInvalidatedException) {
            throw KeychainFailure.KeyInvalidated()
        } catch (_: AEADBadTagException) {
            throw KeychainFailure.KeyInvalidated()
        } catch (_: Exception) {
            throw KeychainFailure.OperationFailed()
        }
    }
