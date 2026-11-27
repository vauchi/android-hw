// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.Manifest
import android.app.Application
import android.os.Looper
import android.view.SurfaceView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidCameraBackendTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private class Host : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val host = Host()
    private val events = mutableListOf<Event>()
    private var photoResult: ((ByteArray?) -> Unit)? = null
    private var photoFailure: ((Event) -> Unit)? = null
    private var photoCloses = 0
    private val backend =
        AndroidCameraBackend(
            context,
            { host },
            PhotoCaptureHost { callback, failure ->
                photoResult = callback
                photoFailure = failure
                AutoCloseable { photoCloses++ }
            },
            events::add,
        )

    @Before
    fun denyCameraAtStart() {
        shadowOf(context).denyPermissions(Manifest.permission.CAMERA)
        host.registry.currentState = Lifecycle.State.RESUMED
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun denialReportsTheCameraPermissionWithoutWaitingForAPrompt() {
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.QrScan, false), SurfaceView(context), events::add)
        settle()
        assertEquals(listOf(Event.PermissionDenied("camera")), events)
        lease.close()
        settle()

        assertEquals(listOf(Event.PermissionDenied("camera")), events)
        assertEquals(0, photoCloses)
        assertEquals(null, photoResult)
    }

    @Test
    fun cancellationBeforeTheQueuedStartCannotAcquireTheCamera() {
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        lease.close()
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        settle()

        assertEquals(emptyList<Event>(), events)
        assertEquals(null, photoResult)
        assertEquals(0, photoCloses)
    }

    @Test
    fun aPhotoResultIsCopiedIntoTheCanonicalEventAndReleased() {
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        val bytes = byteArrayOf(1, 2, 3)
        photoResult!!.invoke(bytes)
        bytes[0] = 99
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.ImageReceived(listOf(1u, 2u, 3u).map { it.toUByte() })), events)
        assertEquals(1, photoCloses)
    }

    @Test
    fun aMissingHostDeclinesQrCaptureBeforeRequestingPermission() {
        host.registry.currentState = Lifecycle.State.DESTROYED
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.QrScan, false), SurfaceView(context), events::add)
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.HardwareUnavailable("camera")), events)
        assertEquals(null, photoResult)
    }

    @Test
    fun aNativePhotoFailureIsTerminalAndFencesLateResults() {
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        photoFailure!!.invoke(Event.HardwareError("camera_photo_read_failed", "camera"))
        settle()
        photoResult!!.invoke(byteArrayOf(1, 2, 3))
        photoFailure!!.invoke(Event.PermissionDenied("camera"))
        lease.close()
        settle()

        assertEquals(listOf(Event.HardwareError("camera_photo_read_failed", "camera")), events)
        assertEquals(1, photoCloses)
    }

    @Test
    fun thePhotoFailureChannelCannotInjectUnrelatedEvents() {
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        photoFailure!!.invoke(Event.QrScanned("private-payload"))
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.HardwareError("camera_photo_result_invalid", "camera")), events)
        assertEquals(1, photoCloses)
    }

    @Test
    fun permissionRevokedAtNativePhotoAcquisitionIsReportedAsDenial() {
        shadowOf(context).grantPermissions(Manifest.permission.CAMERA)
        val revoked =
            AndroidCameraBackend(
                context,
                { host },
                PhotoCaptureHost { _, _ -> throw SecurityException("sensitive-native-description") },
                events::add,
            )
        val lease = revoked.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        lease.close()
        settle()
        assertEquals(listOf(Event.PermissionDenied("camera")), events)
        assertEquals(0, photoCloses)
    }
}
