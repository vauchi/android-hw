// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.KeyStore
import java.util.concurrent.CancellationException
import javax.crypto.Cipher

class AndroidUserPresencePort internal constructor(
    context: Context,
    private val activity: () -> FragmentActivity?,
    private val promptFor: (FragmentActivity) -> UserPresencePrompt,
) {
    private val application = context.applicationContext
    private val guard = Any()
    private var backend: UserPresenceSecretPort? = null

    constructor(context: Context, activity: () -> FragmentActivity?) :
        this(context, activity, { owner ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                AndroidUserPresencePrompt(owner)
            } else {
                error("user-presence sealing requires API 30")
            }
        })

    fun canSealUserPresence(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return try {
            val available =
                BiometricManager.from(application).canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                ) == BiometricManager.BIOMETRIC_SUCCESS
            if (!available) return false
            KeyStore.getInstance("AndroidKeyStore").load(null)
            true
        } catch (_: Exception) {
            false
        }
    }

    suspend fun execute(command: Command): Event? {
        if (command !is Command.CreateUserPresenceSecret && command !is Command.RevealUserPresenceSecret) return null
        currentCoroutineContext().ensureActive()
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || activity() == null || !canSealUserPresence()) {
                return Event.HardwareUnavailable("user_presence")
            }
            nativeBackend().execute(command)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Event.HardwareUnavailable("user_presence")
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun nativeBackend(): UserPresenceSecretPort =
        synchronized(guard) {
            backend ?: UserPresenceSecretPort(
                AndroidUserPresenceKeystore(),
                object : UserPresencePrompt {
                    override suspend fun authenticate(
                        reason: String,
                        cipher: Cipher,
                        binding: UserPresenceBinding?,
                    ): UserPresenceCheck {
                        val owner = activity() ?: return UserPresenceCheck.Failed
                        return promptFor(owner).authenticate(reason, cipher, binding)
                    }
                },
                SharedPreferencesUserPresenceStore(application),
            ).also { backend = it }
        }
}
