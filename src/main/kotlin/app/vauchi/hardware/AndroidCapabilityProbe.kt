// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.biometric.BiometricManager
import app.vauchi.contract.AudioCapability
import app.vauchi.contract.BiometricType
import app.vauchi.contract.DeviceCapabilities
import app.vauchi.contract.Platform

internal class AndroidCapabilityProbe(
    context: Context,
    private val audio: () -> AudioCapability,
    private val motion: () -> Boolean,
    private val userPresence: () -> Boolean,
) {
    private val application = context.applicationContext

    fun detect(): DeviceCapabilities {
        val cameras =
            read<UByte?>(null) {
                val manager = application.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return@read null
                val ids = manager.cameraIdList
                if (ids.size > UByte.MAX_VALUE.toInt()) return@read null
                // CameraXCapture selects front/back directions rather than individual auxiliary lenses.
                val directions = mutableSetOf<Int>()
                for (id in ids) {
                    val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ?: return@read null
                    when (facing) {
                        CameraCharacteristics.LENS_FACING_FRONT, CameraCharacteristics.LENS_FACING_BACK -> directions.add(facing)
                        CameraCharacteristics.LENS_FACING_EXTERNAL -> Unit
                        else -> return@read null
                    }
                }
                directions.size.toUByte()
            }
        val biometrics =
            read(false) {
                BiometricManager.from(application).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
                    BiometricManager.BIOMETRIC_SUCCESS
            }
        return DeviceCapabilities(
            audio = read(AudioCapability.None, audio),
            biometricType = if (biometrics) biometricType() else null,
            cameraCount = cameras,
            canSealUserPresence = read(false, userPresence),
            deviceName = Build.MODEL?.trim()?.takeUnless { it.isEmpty() || it == Build.UNKNOWN },
            hasAccelerometer = read(false, motion),
            hasBiometrics = biometrics,
            hasBle = has(PackageManager.FEATURE_BLUETOOTH_LE),
            hasCamera = cameras?.let { it.toInt() > 0 } ?: has(PackageManager.FEATURE_CAMERA_ANY),
            hasInternet = true,
            hasNfc = has(PackageManager.FEATURE_NFC),
            hasSecureEnclave = has(PackageManager.FEATURE_STRONGBOX_KEYSTORE),
            // This shell does not implement a USB data-transfer adapter (ADR-077).
            hasUsbPort = false,
            platform = Platform.Android,
        )
    }

    private fun biometricType(): BiometricType? =
        when {
            has(PackageManager.FEATURE_FINGERPRINT) -> BiometricType.Fingerprint
            has(PackageManager.FEATURE_FACE) -> BiometricType.FaceId
            has(PackageManager.FEATURE_IRIS) -> BiometricType.Iris
            else -> null
        }

    private fun has(feature: String): Boolean = read(false) { application.packageManager.hasSystemFeature(feature) }

    private inline fun <T> read(
        fallback: T,
        query: () -> T,
    ): T =
        try {
            query()
        } catch (_: Exception) {
            fallback
        }
}
