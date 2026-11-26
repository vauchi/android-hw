// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package androidx.biometric

import javax.crypto.Cipher

internal fun presenceAuthenticationResult(cipher: Cipher?): BiometricPrompt.AuthenticationResult =
    BiometricPrompt.AuthenticationResult(
        cipher?.let { BiometricPrompt.CryptoObject(it) },
        BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC,
    )
