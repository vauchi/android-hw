// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PreviewCameraPortTest {
    private class Bound(
        val surface: String?,
        val emit: (Event) -> Unit,
    ) {
        var closes = 0
    }

    private class FakeBackend : PreviewCameraBackend<String> {
        val bound = mutableListOf<Bound>()
        var failClose = false

        override fun open(
            request: CameraRequest,
            surface: String?,
            emit: (Event) -> Unit,
        ): AutoCloseable {
            val binding = Bound(surface, emit)
            bound.add(binding)
            return AutoCloseable {
                binding.closes++
                if (failClose) throw IllegalStateException("test cleanup failure")
            }
        }
    }

    private val request = CameraRequest("opaque-preview", CameraPurpose.QrScan, false)

    @Test
    fun captureWaitsForItsExactPreviewAndCancellationReleasesIt() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val capture = port.open(request) { }
        val unrelated = port.attachPreview("other-preview", "other-view")

        assertEquals(0, backend.bound.size)
        val preview = port.attachPreview("opaque-preview", "matching-view")
        assertEquals(listOf("matching-view"), backend.bound.map { it.surface })
        capture.close()
        capture.close()
        preview.close()
        unrelated.close()
        assertEquals(listOf(1), backend.bound.map { it.closes })
    }

    @Test
    fun aPreviewCanArriveBeforeTheCaptureCommand() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val preview = port.attachPreview("opaque-preview", "view")
        val capture = port.open(request) { }

        assertEquals(listOf("view"), backend.bound.map { it.surface })
        preview.close()
        capture.close()
        assertEquals(listOf(1), backend.bound.map { it.closes })
    }

    @Test
    fun replacingAViewDropsItsLateFramesWithoutCancelingTheNewView() {
        val backend = FakeBackend()
        val events = mutableListOf<Event>()
        val port = PreviewCameraPort(backend)
        val capture = port.open(request, events::add)
        val old = port.attachPreview("opaque-preview", "old-view")
        val replacement = port.attachPreview("opaque-preview", "new-view")

        old.close()
        backend.bound.first().emit(Event.QrScanned("old-frame"))
        backend.bound.last().emit(Event.QrScanned("new-frame"))
        assertEquals(listOf(1, 0), backend.bound.map { it.closes })
        assertEquals(listOf(Event.QrScanned("new-frame")), events)
        capture.close()
        replacement.close()
        assertEquals(listOf(1, 1), backend.bound.map { it.closes })
    }

    @Test
    fun detachingAndReattachingRestartsOnlyTheLiveCapture() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val capture = port.open(request) { }
        val first = port.attachPreview("opaque-preview", "first-view")
        first.close()
        val second = port.attachPreview("opaque-preview", "second-view")

        assertEquals(listOf("first-view", "second-view"), backend.bound.map { it.surface })
        capture.close()
        second.close()
        val unused = port.attachPreview("opaque-preview", "after-cancel")
        assertEquals(2, backend.bound.size)
        assertEquals(listOf(1, 1), backend.bound.map { it.closes })
        unused.close()
    }

    @Test
    fun aNativePhotoHostCanStartWithoutAnInAppPreview() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val capture = port.open(request.copy(purpose = CameraPurpose.Photo)) { }

        assertEquals(listOf<String?>(null), backend.bound.map { it.surface })
        capture.close()
        assertEquals(listOf(1), backend.bound.map { it.closes })
    }

    @Test
    fun aFailedCaptureReplacementDoesNotRetainAnUnownedRequest() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val capture = port.open(request) { }
        val preview = port.attachPreview("opaque-preview", "first-view")
        backend.failClose = true

        assertThrows(IllegalStateException::class.java) { port.open(request) { } }

        backend.failClose = false
        preview.close()
        capture.close()
        val recovery = port.attachPreview("opaque-preview", "recovery-view")
        assertEquals(1, backend.bound.size)
        val fresh = port.open(request) { }
        assertEquals(listOf("first-view", "recovery-view"), backend.bound.map { it.surface })
        fresh.close()
        recovery.close()
        assertEquals(listOf(1, 1), backend.bound.map { it.closes })
    }

    @Test
    fun aFailedPreviewReplacementRestoresAnAttachmentItsOwnerCanRelease() {
        val backend = FakeBackend()
        val port = PreviewCameraPort(backend)
        val preview = port.attachPreview("opaque-preview", "first-view")
        val capture = port.open(request) { }
        backend.failClose = true

        assertThrows(IllegalStateException::class.java) { port.attachPreview("opaque-preview", "unowned-view") }

        backend.failClose = false
        preview.close()
        capture.close()
        val fresh = port.open(request) { }
        assertEquals(1, backend.bound.size)
        val recovery = port.attachPreview("opaque-preview", "recovery-view")
        assertEquals(listOf("first-view", "recovery-view"), backend.bound.map { it.surface })
        fresh.close()
        recovery.close()
        assertEquals(listOf(1, 1), backend.bound.map { it.closes })
    }
}
