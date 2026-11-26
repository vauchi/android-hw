// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.UserPresenceBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import kotlin.coroutines.resume

@RequiresApi(Build.VERSION_CODES.R)
class AndroidUserPresencePrompt internal constructor(
    context: Context,
    private val startDialog: (BiometricPrompt.PromptInfo, Cipher, BiometricPrompt.AuthenticationCallback) -> (() -> Unit),
) : UserPresencePrompt {
    private val cancelText = context.getString(android.R.string.cancel)

    constructor(activity: FragmentActivity) : this(activity, nativeDialog(activity))

    override suspend fun authenticate(
        reason: String,
        cipher: Cipher,
        binding: UserPresenceBinding?,
    ): UserPresenceCheck =
        withContext(Dispatchers.Main.immediate) {
            val authenticators =
                when (binding) {
                    UserPresenceBinding.Biometry -> BiometricManager.Authenticators.BIOMETRIC_STRONG
                    UserPresenceBinding.DeviceCredential -> BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    null -> BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                }
            val builder =
                BiometricPrompt.PromptInfo
                    .Builder()
                    .setTitle(reason)
                    .setAllowedAuthenticators(authenticators)
            if (authenticators and BiometricManager.Authenticators.DEVICE_CREDENTIAL == 0) {
                builder.setNegativeButtonText(cancelText)
            }
            val info = builder.build()
            suspendCancellableCoroutine { continuation ->
                val answered = AtomicBoolean()

                fun deliver(outcome: UserPresenceCheck) {
                    if (answered.compareAndSet(false, true) && continuation.isActive) continuation.resume(outcome)
                }
                val callback =
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                            val unlocked = result.cryptoObject?.cipher
                            deliver(if (unlocked === cipher) UserPresenceCheck.Unlocked(cipher) else UserPresenceCheck.Failed)
                        }

                        override fun onAuthenticationError(
                            errorCode: Int,
                            errString: CharSequence,
                        ) {
                            deliver(
                                when (errorCode) {
                                    BiometricPrompt.ERROR_USER_CANCELED,
                                    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                                    BiometricPrompt.ERROR_CANCELED,
                                    -> UserPresenceCheck.Cancelled

                                    else -> UserPresenceCheck.Failed
                                },
                            )
                        }
                    }
                val cancel = startDialog(info, cipher, callback)
                continuation.invokeOnCancellation {
                    answered.set(true)
                    cancel()
                }
            }
        }

    private companion object {
        fun nativeDialog(
            activity: FragmentActivity,
        ): (BiometricPrompt.PromptInfo, Cipher, BiometricPrompt.AuthenticationCallback) -> (() -> Unit) =
            { info, cipher, callback ->
                val executor = ContextCompat.getMainExecutor(activity)
                val dialog = BiometricPrompt(activity, executor, callback)
                try {
                    dialog.authenticate(info, BiometricPrompt.CryptoObject(cipher))
                } catch (error: Exception) {
                    dialog.cancelAuthentication()
                    throw error
                }
                val cancel: () -> Unit = { executor.execute { dialog.cancelAuthentication() } }
                cancel
            }
    }
}
