// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Event

fun interface PreviewCameraBackend<V : Any> {
    fun open(
        request: CameraRequest,
        surface: V?,
        emit: (Event) -> Unit,
    ): AutoCloseable
}

class PreviewCameraPort<V : Any>(
    private val backend: PreviewCameraBackend<V>,
) : CameraPort {
    private inner class Preview(
        val surface: V,
    )

    private inner class Capture(
        val request: CameraRequest,
        val emit: (Event) -> Unit,
    ) {
        var active = true
        var binding: Binding? = null
    }

    private inner class Binding(
        val capture: Capture,
        val preview: Preview?,
    ) {
        var active = true
        var lease: AutoCloseable? = null
    }

    private val monitor = Any()
    private val previews = mutableMapOf<String, Preview>()
    private val captures = mutableMapOf<String, Capture>()

    override fun open(
        request: CameraRequest,
        emit: (Event) -> Unit,
    ): AutoCloseable {
        val capture = Capture(request, emit)
        val previous =
            synchronized(monitor) {
                captures.put(request.previewId, capture)?.also { it.active = false }
            }
        try {
            previous?.let { unbind(it, it.binding) }
            connect(capture)
        } catch (error: Exception) {
            val binding =
                synchronized(monitor) {
                    capture.active = false
                    if (captures[request.previewId] === capture) captures.remove(request.previewId)
                    capture.binding
                }
            try {
                unbind(capture, binding)
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
        return AutoCloseable {
            val binding =
                synchronized(monitor) {
                    capture.active = false
                    if (captures[request.previewId] === capture) captures.remove(request.previewId)
                    capture.binding
                }
            unbind(capture, binding)
        }
    }

    fun attachPreview(
        previewId: String,
        surface: V,
    ): AutoCloseable {
        val preview = Preview(surface)
        val (capture, previous, previousPreview) =
            synchronized(monitor) {
                val previousPreview = previews.put(previewId, preview)
                val capture = captures[previewId]
                Triple(capture, capture?.binding?.takeIf { it.preview != null }, previousPreview)
            }
        try {
            if (capture != null) {
                unbind(capture, previous)
                connect(capture)
            }
        } catch (error: Exception) {
            val binding =
                synchronized(monitor) {
                    if (previews[previewId] === preview) {
                        if (previousPreview == null) previews.remove(previewId) else previews[previewId] = previousPreview
                    }
                    capture?.binding?.takeIf { it.preview === preview }
                }
            try {
                if (capture != null) unbind(capture, binding)
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
        return AutoCloseable {
            val bound =
                synchronized(monitor) {
                    if (previews[previewId] !== preview) return@AutoCloseable
                    previews.remove(previewId)
                    captures[previewId]?.binding?.takeIf { it.preview === preview }
                }
            bound?.let { unbind(it.capture, it) }
        }
    }

    private fun connect(capture: Capture) {
        val binding =
            synchronized(monitor) {
                if (!capture.active || captures[capture.request.previewId] !== capture || capture.binding != null) return
                val preview = previews[capture.request.previewId]
                if (capture.request.purpose == CameraPurpose.QrScan && preview == null) return
                Binding(capture, if (capture.request.purpose == CameraPurpose.QrScan) preview else null)
                    .also { capture.binding = it }
            }
        val lease =
            try {
                backend.open(capture.request, binding.preview?.surface) { event ->
                    val live =
                        synchronized(monitor) {
                            capture.active && capture.binding === binding && binding.active
                        }
                    if (live) capture.emit(event)
                }
            } catch (_: Exception) {
                unbind(capture, binding)
                capture.emit(Event.HardwareError(error = "preview_bind_failed", transport = "camera"))
                return
            }
        val retained =
            synchronized(monitor) {
                if (capture.active && capture.binding === binding && binding.active) {
                    binding.lease = lease
                    true
                } else {
                    false
                }
            }
        if (!retained) lease.close()
    }

    private fun unbind(
        capture: Capture,
        expected: Binding?,
    ) {
        if (expected == null) return
        val lease =
            synchronized(monitor) {
                if (capture.binding !== expected) return
                capture.binding = null
                expected.active = false
                expected.lease.also { expected.lease = null }
            }
        lease?.close()
    }
}
