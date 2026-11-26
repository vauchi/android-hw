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
    private var permissionResult: ((Boolean) -> Unit)? = null
    private var photoResult: ((ByteArray?) -> Unit)? = null
    private var permissionRequests = 0
    private var permissionCloses = 0
    private var photoCloses = 0
    private val backend =
        AndroidCameraBackend(
            context,
            { host },
            CameraPermissionHost { callback ->
                permissionRequests++
                permissionResult = callback
                AutoCloseable { permissionCloses++ }
            },
            PhotoCaptureHost { callback ->
                photoResult = callback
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
    fun denialReportsTheCameraPermissionAndReleasesItsRequest() {
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.QrScan, false), SurfaceView(context), events::add)
        settle()
        assertEquals(1, permissionRequests)

        permissionResult!!.invoke(false)
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.PermissionDenied("camera")), events)
        assertEquals(1, permissionCloses)
        assertEquals(null, photoResult)
    }

    @Test
    fun aGrantArrivingAfterCancellationCannotStartCameraWork() {
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        assertEquals(1, permissionRequests)
        lease.close()
        settle()
        permissionResult!!.invoke(true)
        settle()

        assertEquals(emptyList<Event>(), events)
        assertEquals(null, photoResult)
        assertEquals(1, permissionCloses)
    }

    @Test
    fun aPhotoResultIsCopiedIntoTheCanonicalEventAndReleased() {
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.Photo, false), null, events::add)
        settle()
        assertEquals(1, permissionRequests)
        permissionResult!!.invoke(true)
        settle()
        val bytes = byteArrayOf(1, 2, 3)
        photoResult!!.invoke(bytes)
        bytes[0] = 99
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.PermissionGranted("camera"), Event.ImageReceived(listOf(1u, 2u, 3u).map { it.toUByte() })), events)
        assertEquals(1, photoCloses)
        assertEquals(1, permissionCloses)
    }

    @Test
    fun aMissingHostDeclinesQrCaptureBeforeRequestingPermission() {
        host.registry.currentState = Lifecycle.State.DESTROYED
        val lease = backend.open(CameraRequest("opaque", CameraPurpose.QrScan, false), SurfaceView(context), events::add)
        settle()
        lease.close()
        settle()

        assertEquals(listOf(Event.HardwareUnavailable("camera")), events)
        assertEquals(0, permissionRequests)
    }
}
