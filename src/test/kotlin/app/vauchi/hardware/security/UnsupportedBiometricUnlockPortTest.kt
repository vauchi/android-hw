// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.security

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Event
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Feature: duress_mode.feature; preserve the existing strong authentication policy.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 29])
class UnsupportedBiometricUnlockPortTest {
    @Test
    fun unsupportedStrongCredentialCombinationNeverFallsBackToAWeakerPrompt() =
        runBlocking {
            val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup()
            try {
                val device = UnlockDialogDevice()
                val port =
                    AndroidBiometricUnlockPort(
                        { activity.get() },
                        "Unlock",
                        "Try again.",
                        null,
                        { _, _ -> BiometricManager.BIOMETRIC_SUCCESS },
                        device::create,
                    )
                assertEquals(Event.HardwareUnavailable("biometric"), port.unlock())
                assertEquals(emptyList<BiometricPrompt.AuthenticationCallback>(), device.callbacks)
                assertEquals(0, device.cancels)
            } finally {
                activity.pause().stop().destroy()
            }
        }
}
