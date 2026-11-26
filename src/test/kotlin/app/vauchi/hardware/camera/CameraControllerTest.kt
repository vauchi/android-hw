// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControllerTest {
    private class Opened(
        val request: CameraRequest,
        val emit: (Event) -> Unit,
    ) {
        var closed = false
    }

    private class FakeCamera : CameraPort {
        val opened = mutableListOf<Opened>()
        var immediate: Event? = null
        var failOpen = false

        override fun open(
            request: CameraRequest,
            emit: (Event) -> Unit,
        ): AutoCloseable {
            if (failOpen) throw IllegalStateException("private-test-detail")
            val capture = Opened(request, emit)
            opened.add(capture)
            immediate?.let(emit)
            return AutoCloseable { capture.closed = true }
        }
    }

    @Test
    fun captureAndMatchingStopOwnTheCameraLease() {
        val camera = FakeCamera()
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)

        assertTrue(controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan)))
        assertEquals(CameraRequest("opaque-1", CameraPurpose.QrScan, false), camera.opened.single().request)
        assertTrue(controller.execute(Command.CameraStop("other-id")))
        assertFalse(camera.opened.single().closed)
        assertTrue(controller.execute(Command.CameraStop("opaque-1")))
        assertTrue(camera.opened.single().closed)
        assertEquals(emptyList<Event>(), events)
        assertFalse(controller.execute(Command.BleStopScanning))
    }

    @Test
    fun replacingACaptureDropsLateFramesFromTheOldLease() {
        val camera = FakeCamera()
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)
        controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan))
        val old = camera.opened.single()
        controller.execute(Command.CameraCapture("opaque-2", CameraPurpose.QrScan))

        old.emit(Event.QrScanned("late"))
        assertTrue(old.closed)
        assertEquals(emptyList<Event>(), events)
        val current = camera.opened.last()
        current.emit(Event.QrScanned("current"))
        current.emit(Event.QrScanned("duplicate"))

        assertEquals(listOf(Event.QrScanned("current")), events)
        assertTrue(current.closed)
    }

    @Test
    fun switchingCameraReopensTheCurrentCaptureWithTheSameOpaqueId() {
        val camera = FakeCamera()
        val controller = CameraController(camera) { }
        controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.Photo))

        assertTrue(controller.execute(Command.SwitchCamera(true)))

        assertEquals(listOf(false, true), camera.opened.map { it.request.useFront })
        assertEquals(listOf("opaque-1", "opaque-1"), camera.opened.map { it.request.previewId })
        assertTrue(camera.opened.first().closed)
        assertFalse(camera.opened.last().closed)
    }

    @Test
    fun repeatingTheCurrentCameraSelectionDoesNotInterruptCapture() {
        val camera = FakeCamera()
        val controller = CameraController(camera) { }
        controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan))

        assertTrue(controller.execute(Command.SwitchCamera(false)))
        assertEquals(1, camera.opened.size)
        assertFalse(camera.opened.single().closed)
        assertTrue(controller.execute(Command.SwitchCamera(true)))
        assertEquals(2, camera.opened.size)
        assertTrue(controller.execute(Command.SwitchCamera(true)))
        assertEquals(2, camera.opened.size)
        assertFalse(camera.opened.last().closed)
    }

    @Test
    fun permissionRevocationClosesCaptureAndDropsLaterFrames() {
        val camera = FakeCamera()
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)
        controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan))
        val capture = camera.opened.single()

        capture.emit(Event.PermissionDenied("camera"))
        capture.emit(Event.QrScanned("late"))

        assertTrue(capture.closed)
        assertEquals(listOf(Event.PermissionDenied("camera")), events)
    }

    @Test
    fun aSynchronousResultStillClosesTheLeaseReturnedAfterIt() {
        val camera = FakeCamera().apply { immediate = Event.QrScanned("immediate") }
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)

        assertTrue(controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan)))

        assertEquals(listOf(Event.QrScanned("immediate")), events)
        assertTrue(camera.opened.single().closed)
    }

    @Test
    fun anOpenFailureReportsOnlyASanitizedCameraError() {
        val camera = FakeCamera().apply { failOpen = true }
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)

        assertTrue(controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan)))

        assertEquals(listOf(Event.HardwareError("open_failed", "camera")), events)
        assertEquals(emptyList<Opened>(), camera.opened)
    }

    @Test
    fun closingTheControllerReleasesItsLeaseAndRefusesFurtherWork() {
        val camera = FakeCamera()
        val events = mutableListOf<Event>()
        val controller = CameraController(camera, events::add)
        controller.execute(Command.CameraCapture("opaque-1", CameraPurpose.QrScan))
        val old = camera.opened.single()

        controller.close()
        controller.close()
        old.emit(Event.QrScanned("late"))

        assertTrue(old.closed)
        assertEquals(emptyList<Event>(), events)
        assertFalse(controller.execute(Command.CameraCapture("opaque-2", CameraPurpose.Photo)))
        assertEquals(1, camera.opened.size)
    }
}
