// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.biometrics.BiometricManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.AudioCapability
import app.vauchi.contract.BiometricType
import app.vauchi.contract.DeviceCapabilities
import app.vauchi.contract.Event
import app.vauchi.contract.Platform
import app.vauchi.hardware.camera.CameraPort
import app.vauchi.hardware.security.AndroidKeystoreDevice
import app.vauchi.hardware.security.AndroidUserPresencePort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowAudioManager
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowBuild
import org.robolectric.shadows.ShadowCameraCharacteristics
import org.robolectric.shadows.ShadowCameraManager
import org.robolectric.shadows.ShadowSensor
import java.security.Security
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange; security.feature @auth
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareCapabilitiesTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val features = shadowOf(application.packageManager)
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private val cameras = shadowOf(application.getSystemService(Context.CAMERA_SERVICE) as CameraManager)
    private val audio = shadowOf(application.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
    private var accept = true
    private var captureStarts = 0

    @Before
    fun prepareNativeFacts() {
        for (feature in listOf(
            PackageManager.FEATURE_NFC,
            PackageManager.FEATURE_BLUETOOTH_LE,
            PackageManager.FEATURE_CAMERA_ANY,
            PackageManager.FEATURE_MICROPHONE,
            PackageManager.FEATURE_SENSOR_ACCELEROMETER,
            PackageManager.FEATURE_STRONGBOX_KEYSTORE,
            PackageManager.FEATURE_FINGERPRINT,
            PackageManager.FEATURE_FACE,
            PackageManager.FEATURE_IRIS,
        )) {
            features.setSystemFeature(feature, false)
        }
        audio.setOutputDevices(emptyList())
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        ShadowBuild.setModel("Rig model")
        if (Build.VERSION.SDK_INT >= 30) enroll(false)
    }

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
        AndroidKeystoreDevice.uninstall()
    }

    private fun owner(native: AndroidUserPresencePort? = null): AndroidHardwareExecutor =
        AndroidHardwareExecutor(
            application,
            CameraPort { _, _ ->
                captureStarts++
                AutoCloseable {}
            },
            Executor(Runnable::run),
            userPresence = native,
            onEvent = { if (accept) events.add(it) else false },
        ).also(owners::add)

    private fun report(executor: AndroidHardwareExecutor = owner()): DeviceCapabilities {
        assertTrue(executor.reportCapabilities())
        return (events.last() as Event.HardwareCapabilitiesReported).capabilities
    }

    private fun addCamera(
        id: String,
        facing: Int = CameraCharacteristics.LENS_FACING_BACK,
    ) {
        val characteristics = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(characteristics).set(CameraCharacteristics.LENS_FACING, facing)
        cameras.addCamera(id, characteristics)
    }

    @Test
    fun missingHardwareReportsCanonicalConservativeFactsAndTheNativeModel() {
        val capabilities = report()
        assertEquals(Platform.Android, capabilities.platform)
        assertEquals("Rig model", capabilities.deviceName)
        assertEquals(0.toUByte(), capabilities.cameraCount)
        assertFalse(capabilities.hasCamera)
        assertFalse(capabilities.hasBle)
        assertFalse(capabilities.hasNfc)
        assertFalse(capabilities.hasAccelerometer)
        assertFalse(capabilities.hasBiometrics)
        assertNull(capabilities.biometricType)
        assertEquals(AudioCapability.None, capabilities.audio)
        assertFalse(capabilities.canSealUserPresence)
        assertFalse(capabilities.hasUsbPort)
        assertTrue(capabilities.hasInternet)
    }

    @Test
    fun presentHardwareRemainsReportableBeforeRuntimePermissionsAreGranted() {
        features.setSystemFeature(PackageManager.FEATURE_NFC, true)
        features.setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        features.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        features.setSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE, true)
        addCamera("rear")
        val capabilities = report()
        assertTrue(capabilities.hasNfc)
        assertTrue(capabilities.hasBle)
        assertTrue(capabilities.hasCamera)
        assertTrue(capabilities.hasSecureEnclave)
        assertEquals(1.toUByte(), capabilities.cameraCount)
        assertEquals(1, events.size)
    }

    @Test
    fun refreshCountsCurrentNativeCamerasWithoutOpeningCapture() {
        val executor = owner()
        addCamera("rear")
        assertEquals(1.toUByte(), report(executor).cameraCount)
        addCamera("front", CameraCharacteristics.LENS_FACING_FRONT)
        assertEquals(2.toUByte(), report(executor).cameraCount)
        assertEquals(0, captureStarts)
    }

    @Test
    fun motionCapabilityRequiresTheNativeSensorAndNotOnlyAFeatureFlag() {
        features.setSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER, true)
        val executor = owner()
        assertFalse(report(executor).hasAccelerometer)
        val sensors = application.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        assertTrue(report(executor).hasAccelerometer)
    }

    @Test
    fun audioCapabilityUsesTheSamePermissionAndRouteProbeAsProductionCapture() {
        features.setSystemFeature(PackageManager.FEATURE_MICROPHONE, true)
        val executor = owner()
        audio.setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        assertEquals(AudioCapability.EmitOnly, report(executor).audio)
        shadowOf(application).grantPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(AudioCapability.Full, report(executor).audio)
        audio.setOutputDevices(emptyList())
        assertEquals(AudioCapability.ReceiveOnly, report(executor).audio)
        shadowOf(application).denyPermissions(Manifest.permission.RECORD_AUDIO)
        assertEquals(AudioCapability.None, report(executor).audio)
    }

    @Test
    @Config(shadows = [UnavailableCameraList::class])
    fun aFailedNativeCameraQueryPreservesOtherFactsAndReportsAnUnknownCount() {
        features.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        features.setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        val capabilities = report()
        assertNull(capabilities.cameraCount)
        assertTrue(capabilities.hasCamera)
        assertTrue(capabilities.hasBle)
        assertEquals(1, events.size)
    }

    @Test
    fun nativeCameraCountsOutsideTheContractRangeDoNotWrap() {
        features.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        repeat(256) { addCamera("camera-$it") }
        val capabilities = report()
        assertNull(capabilities.cameraCount)
        assertTrue(capabilities.hasCamera)
    }

    @Test
    @Config(shadows = [UnavailableAudioProperties::class])
    fun failedAudioQueriesPreserveOtherCapabilityFacts() {
        features.setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        val capabilities = report()
        assertEquals(AudioCapability.None, capabilities.audio)
        assertTrue(capabilities.hasBle)
        assertEquals(1, events.size)
    }

    @Test
    fun multipleRearLensesDoNotAdvertiseAnUnavailableFrontCameraSwitch() {
        addCamera("wide")
        addCamera("telephoto")
        val executor = owner()
        assertEquals(1.toUByte(), report(executor).cameraCount)
        addCamera("front", CameraCharacteristics.LENS_FACING_FRONT)
        assertEquals(2.toUByte(), report(executor).cameraCount)
        assertEquals(0, captureStarts)
    }

    @Test
    fun missingLensMetadataReportsAnUnknownCount() {
        features.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        cameras.addCamera("unknown", ShadowCameraCharacteristics.newCameraCharacteristics())
        val capabilities = report()
        assertNull(capabilities.cameraCount)
        assertTrue(capabilities.hasCamera)
    }

    @Test
    fun anExternalOnlyDeviceDoesNotClaimAFrontOrRearCaptureTarget() {
        features.setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true)
        addCamera("external", CameraCharacteristics.LENS_FACING_EXTERNAL)
        val capabilities = report()
        assertEquals(0.toUByte(), capabilities.cameraCount)
        assertFalse(capabilities.hasCamera)
    }

    @Test
    @Config(sdk = [30, 35])
    fun sealingRequiresConfiguredNativeSupportAndDoesNotCreateKeysDuringProbing() {
        AndroidKeystoreDevice.install()
        enroll(true)
        assertFalse(report().canSealUserPresence)
        val native = AndroidUserPresencePort(application) { null }
        val executor = owner(native)
        assertTrue(report(executor).canSealUserPresence)
        assertEquals(emptySet<String>(), AndroidKeystoreDevice.aliases())
        Security.removeProvider("AndroidKeyStore")
        assertFalse(report(executor).canSealUserPresence)
    }

    @Test
    @Config(sdk = [30, 35])
    fun biometricKindRequiresNativeEnrollmentAndRefreshesAfterRevocation() {
        enroll(true)
        features.setSystemFeature(PackageManager.FEATURE_FINGERPRINT, true)
        features.setSystemFeature(PackageManager.FEATURE_FACE, true)
        val executor = owner()
        assertEquals(BiometricType.Fingerprint, report(executor).biometricType)
        features.setSystemFeature(PackageManager.FEATURE_FINGERPRINT, false)
        assertEquals(BiometricType.FaceId, report(executor).biometricType)
        features.setSystemFeature(PackageManager.FEATURE_FACE, false)
        features.setSystemFeature(PackageManager.FEATURE_IRIS, true)
        assertEquals(BiometricType.Iris, report(executor).biometricType)
        enroll(false)
        val revoked = report(executor)
        assertFalse(revoked.hasBiometrics)
        assertNull(revoked.biometricType)
    }

    @Test
    fun unknownDeviceModelsRemainAbsentForCoreToChooseTheirFallback() {
        ShadowBuild.setModel(Build.UNKNOWN)
        assertNull(report().deviceName)
        ShadowBuild.setModel("  ")
        assertNull(report().deviceName)
    }

    @Test
    fun closedOwnersDoNotPublishStartupFacts() {
        val executor = owner()
        executor.close()
        assertFalse(executor.reportCapabilities())
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun failedStartupAdmissionClosesTheOwnerAndReportsRefusal() {
        val executor = owner()
        accept = false
        assertFalse(executor.reportCapabilities())
        accept = true
        assertFalse(executor.reportCapabilities())
        assertEquals(emptyList<Event>(), events)
    }

    private fun enroll(available: Boolean) {
        shadowOf(application.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setIsDeviceSecure(available)
        Shadow
            .extract<ShadowBiometricManager>(application.getSystemService(Context.BIOMETRIC_SERVICE) as BiometricManager)
            .setCanAuthenticate(available)
    }
}

@Implements(CameraManager::class)
class UnavailableCameraList : ShadowCameraManager() {
    @Implementation
    override fun getCameraIdList(): Array<String> = throw SecurityException("private native camera information")
}

@Implements(AudioManager::class)
class UnavailableAudioProperties : ShadowAudioManager() {
    @Implementation
    fun getProperty(key: String): String = throw SecurityException("private native audio information")
}
