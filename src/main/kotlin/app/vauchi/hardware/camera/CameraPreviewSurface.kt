// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import java.util.concurrent.Executor

internal class CameraPreviewSurface(
    private val view: SurfaceView,
    private val main: Executor,
    private val onFailure: () -> Unit,
) : Preview.SurfaceProvider,
    AutoCloseable {
    private val pending = mutableSetOf<Attachment>()
    private var closed = false

    override fun onSurfaceRequested(request: SurfaceRequest) {
        if (closed) {
            request.willNotProvideSurface()
            return
        }
        val attachment = Attachment(request)
        pending.add(attachment)
        view.holder.addCallback(attachment)
        request.addRequestCancellationListener(main) { attachment.remove() }
        view.holder.setFixedSize(request.resolution.width, request.resolution.height)
        attachment.provide(view.holder)
    }

    private inner class Attachment(
        private val request: SurfaceRequest,
    ) : SurfaceHolder.Callback {
        private var provided = false
        private var destroyed = false

        fun provide(holder: SurfaceHolder) {
            if (closed || provided || !holder.surface.isValid) return
            if (holder.surfaceFrame.width() != request.resolution.width || holder.surfaceFrame.height() != request.resolution.height) return
            provided = true
            request.provideSurface(holder.surface, main) { result ->
                remove()
                if (!closed && result.resultCode == SurfaceRequest.Result.RESULT_INVALID_SURFACE) onFailure()
            }
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            if (provided && destroyed) {
                // CameraX needs a fresh request after SurfaceView recreates
                // its OS-owned surface; the old Surface cannot be reused.
                request.invalidate()
                remove()
            } else {
                provide(holder)
            }
        }

        override fun surfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int,
        ) = provide(holder)

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            destroyed = true
        }

        fun remove() {
            view.holder.removeCallback(this)
            pending.remove(this)
        }

        fun stop() {
            if (!provided) request.willNotProvideSurface()
            remove()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        pending.toList().forEach { it.stop() }
    }
}
