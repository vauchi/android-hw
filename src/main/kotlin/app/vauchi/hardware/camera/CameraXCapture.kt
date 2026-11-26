// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.content.Context
import android.util.Size
import android.view.SurfaceView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.vauchi.contract.Event
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class CameraXCapture(
    context: Context,
    private var owner: LifecycleOwner?,
    private var surface: SurfaceView?,
    private val request: CameraRequest,
    private var emit: ((Event) -> Unit)?,
    private val onFailure: (Event) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val main = ContextCompat.getMainExecutor(context)
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var surfaceBinding: CameraPreviewSurface? = null

    init {
        val future = ProcessCameraProvider.getInstance(context)
        val reference = WeakReference(this)
        future.addListener({
            val capture = reference.get()
            if (capture != null && !capture.closed.get()) {
                try {
                    capture.bind(future.get())
                } catch (_: Exception) {
                    capture.fail("camera_bind_failed")
                }
            }
        }, main)
    }

    private fun bind(cameraProvider: ProcessCameraProvider) {
        val host = owner
        val view = surface
        if (closed.get() || host == null || view == null || host.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            close()
            return
        }
        provider = cameraProvider
        val selector = if (request.useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!cameraProvider.hasCamera(selector)) {
            emit?.invoke(Event.HardwareUnavailable("camera"))
            close()
            return
        }
        val resolution =
            ResolutionSelector
                .Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                ).build()
        val binding = CameraPreviewSurface(view, main) { fail("camera_surface_failed") }
        surfaceBinding = binding
        val previewUseCase = Preview.Builder().setResolutionSelector(resolution).build()
        preview = previewUseCase
        previewUseCase.setSurfaceProvider(main, binding)
        val analysisUseCase =
            ImageAnalysis
                .Builder()
                .setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
        analysis = analysisUseCase
        analysisUseCase.setAnalyzer(worker) { image ->
            try {
                if (!closed.get()) {
                    val plane = image.planes.firstOrNull()
                    if (plane != null) {
                        val text = NativeQrDecoder.decode(plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride)
                        if (text != null && !closed.get()) emit?.invoke(Event.QrScanned(text))
                    }
                }
            } catch (_: Exception) {
                main.execute { fail("camera_frame_failed") }
            } finally {
                image.close()
            }
        }
        cameraProvider.bindToLifecycle(host, selector, previewUseCase, analysisUseCase)
    }

    private fun fail(error: String) {
        if (closed.get()) return
        try {
            emit?.invoke(Event.HardwareError(error = error, transport = "camera"))
        } finally {
            close()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.execute {
            try {
                analysis?.clearAnalyzer()
                val cases = listOfNotNull(preview, analysis).toTypedArray()
                if (cases.isNotEmpty()) provider?.unbind(*cases)
                surfaceBinding?.close()
            } catch (_: Exception) {
                onFailure(Event.HardwareError(error = "camera_cleanup_failed", transport = "camera"))
            } finally {
                worker.shutdown()
                owner = null
                surface = null
                emit = null
                provider = null
                preview = null
                analysis = null
                surfaceBinding = null
            }
        }
    }
}
