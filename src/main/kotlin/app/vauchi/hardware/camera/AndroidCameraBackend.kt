// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.view.SurfaceView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.ContractBytes
import app.vauchi.contract.Event
import java.util.concurrent.atomic.AtomicBoolean

fun interface CameraPermissionHost {
    fun request(onResult: (Boolean) -> Unit): AutoCloseable
}

fun interface PhotoCaptureHost {
    fun capture(onResult: (ByteArray?) -> Unit): AutoCloseable
}

class AndroidCameraBackend(
    context: Context,
    private val owner: () -> LifecycleOwner?,
    private val permissions: CameraPermissionHost,
    private val photos: PhotoCaptureHost,
    private val onFailure: (Event) -> Unit,
) : PreviewCameraBackend<SurfaceView> {
    private val application = context.applicationContext
    private val main = ContextCompat.getMainExecutor(application)

    override fun open(
        request: CameraRequest,
        surface: SurfaceView?,
        emit: (Event) -> Unit,
    ): AutoCloseable {
        val session = Session(emit)
        main.execute {
            if (session.closed.get()) return@execute
            if (request.purpose == CameraPurpose.QrScan &&
                (surface == null || owner()?.lifecycle?.currentState in listOf(null, Lifecycle.State.DESTROYED))
            ) {
                session.finish(Event.HardwareUnavailable("camera"))
                return@execute
            }
            val start = {
                if (!session.closed.get()) {
                    when (request.purpose) {
                        CameraPurpose.Photo -> {
                            session.own(
                                photos.capture { bytes ->
                                    if (!session.closed.get()) {
                                        val event =
                                            bytes?.let { Event.ImageReceived(ContractBytes.copyOf(it)) }
                                                ?: Event.ImagePickCancelled
                                        main.execute { session.finish(event) }
                                    }
                                },
                            )
                        }

                        CameraPurpose.QrScan -> {
                            val lifecycle = owner()
                            if (lifecycle == null || surface == null || lifecycle.lifecycle.currentState == Lifecycle.State.DESTROYED) {
                                session.finish(Event.HardwareUnavailable("camera"))
                            } else {
                                session.own(CameraXCapture(application, lifecycle, surface, request, session::report, onFailure))
                            }
                        }
                    }
                }
            }
            try {
                if (ContextCompat.checkSelfPermission(application, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    start()
                } else {
                    val answered = AtomicBoolean(false)
                    session.own(
                        permissions.request { granted ->
                            main.execute {
                                if (!session.closed.get() && answered.compareAndSet(false, true)) {
                                    if (granted) {
                                        session.report(Event.PermissionGranted("camera"))
                                        try {
                                            start()
                                        } catch (_: Exception) {
                                            session.finish(Event.HardwareError(error = "camera_start_failed", transport = "camera"))
                                        }
                                    } else {
                                        session.finish(Event.PermissionDenied("camera"))
                                    }
                                }
                            }
                        },
                    )
                }
            } catch (_: Exception) {
                session.finish(Event.HardwareError(error = "camera_start_failed", transport = "camera"))
            }
        }
        return session
    }

    private inner class Session(
        private var emit: ((Event) -> Unit)?,
    ) : AutoCloseable {
        val closed = AtomicBoolean(false)
        private val resources = mutableListOf<AutoCloseable>()

        fun own(resource: AutoCloseable) {
            if (closed.get()) closeResource(resource) else resources.add(resource)
        }

        fun report(event: Event) {
            if (!closed.get()) emit?.invoke(event)
        }

        fun finish(event: Event) {
            try {
                report(event)
            } finally {
                close()
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            main.execute {
                emit = null
                resources.reversed().forEach(::closeResource)
                resources.clear()
            }
        }

        private fun closeResource(resource: AutoCloseable) {
            try {
                resource.close()
            } catch (_: Exception) {
                onFailure(Event.HardwareError(error = "camera_cleanup_failed", transport = "camera"))
            }
        }
    }
}
