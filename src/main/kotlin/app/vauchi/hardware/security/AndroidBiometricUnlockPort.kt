// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import android.os.Looper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.vauchi.contract.Event
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Native timed-keychain authentication; Core retains the unlock and duress decisions. */
class AndroidBiometricUnlockPort internal constructor(
    private val activity: () -> FragmentActivity?,
    private val title: String,
    private val failureMessage: String,
    private val subtitle: String?,
    private val canAuthenticate: (FragmentActivity, Int) -> Int,
    private val createDialog: (FragmentActivity, BiometricPrompt.AuthenticationCallback) -> NativeBiometricUnlockDialog,
) {
    /** Supply localized native copy, including safe text for errors rendered by Core. */
    constructor(
        activity: () -> FragmentActivity?,
        title: String,
        failureMessage: String,
        subtitle: String? = null,
    ) : this(activity, title, failureMessage, subtitle, { owner, authenticators ->
        BiometricManager.from(owner).canAuthenticate(authenticators)
    }, ::nativeDialog)

    init {
        require(title.isNotBlank() && failureMessage.isNotBlank()) { "Native authentication text is required" }
    }

    private var active = false

    /** Null is native user dismissal, which leaves Core's existing lock screen in place. */
    suspend fun unlock(): Event? =
        withContext(Dispatchers.Main.immediate) {
            if (active) return@withContext Event.HardwareUnavailable("biometric")
            active = true
            try {
                val owner =
                    try {
                        activity()
                    } catch (_: Exception) {
                        null
                    }
                if (owner == null || owner.isFinishing || owner.isDestroyed ||
                    !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                ) {
                    return@withContext Event.HardwareUnavailable("biometric")
                }
                val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
                val available =
                    try {
                        canAuthenticate(owner, authenticators) == BiometricManager.BIOMETRIC_SUCCESS
                    } catch (
                        _: Exception,
                    ) {
                        false
                    }
                if (!available) return@withContext Event.HardwareUnavailable("biometric")
                val info =
                    try {
                        BiometricPrompt.PromptInfo
                            .Builder()
                            .setTitle(title)
                            .apply { subtitle?.let { setSubtitle(it) } }
                            .setAllowedAuthenticators(authenticators)
                            .build()
                    } catch (_: IllegalArgumentException) {
                        return@withContext Event.HardwareUnavailable("biometric")
                    }
                authenticate(owner, info)
            } finally {
                active = false
            }
        }

    private suspend fun authenticate(
        owner: FragmentActivity,
        info: BiometricPrompt.PromptInfo,
    ): Event? =
        suspendCancellableCoroutine { continuation ->
            val main = ContextCompat.getMainExecutor(owner)
            val answered = AtomicBoolean(false)
            var dialog: NativeBiometricUnlockDialog? = null
            var attached = false
            lateinit var observer: LifecycleEventObserver

            fun onMain(action: () -> Unit) {
                if (Looper.myLooper() == Looper.getMainLooper()) action() else main.execute(action)
            }

            fun release(): Boolean {
                val previous = dialog
                dialog = null
                var clean = true
                if (attached) {
                    attached = false
                    try {
                        owner.lifecycle.removeObserver(observer)
                    } catch (_: Exception) {
                        clean = false
                    }
                }
                try {
                    previous?.cancel()
                } catch (_: Exception) {
                    clean = false
                }
                return clean
            }

            fun finish(event: Event?) {
                if (!answered.compareAndSet(false, true)) return
                val clean = release()
                if (continuation.isActive) {
                    continuation.resume(if (clean) event else Event.HardwareError(failureMessage, "biometric"))
                }
            }

            val callback =
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        onMain { finish(Event.BiometricUnlockSucceeded) }
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        val event =
                            when (errorCode) {
                                BiometricPrompt.ERROR_CANCELED,
                                BiometricPrompt.ERROR_USER_CANCELED,
                                BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                                -> null

                                else -> Event.HardwareError(failureMessage, "biometric")
                            }
                        onMain { finish(event) }
                    }
                }
            observer =
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_DESTROY) finish(Event.HardwareUnavailable("biometric"))
                }
            continuation.invokeOnCancellation {
                answered.set(true)
                onMain { release() }
            }
            try {
                if (!answered.get()) {
                    attached = true
                    owner.lifecycle.addObserver(observer)
                }
                if (!answered.get()) {
                    val acquired = createDialog(owner, callback)
                    dialog = acquired
                    if (answered.get()) release() else acquired.authenticate(info)
                }
            } catch (_: Exception) {
                finish(Event.HardwareError(failureMessage, "biometric"))
            }
        }

    private companion object {
        fun nativeDialog(
            owner: FragmentActivity,
            callback: BiometricPrompt.AuthenticationCallback,
        ): NativeBiometricUnlockDialog {
            val dialog = BiometricPrompt(owner, ContextCompat.getMainExecutor(owner), callback)
            return object : NativeBiometricUnlockDialog {
                override fun authenticate(info: BiometricPrompt.PromptInfo) = dialog.authenticate(info)

                override fun cancel() = dialog.cancelAuthentication()
            }
        }
    }
}

internal interface NativeBiometricUnlockDialog {
    fun authenticate(info: BiometricPrompt.PromptInfo)

    fun cancel()
}
