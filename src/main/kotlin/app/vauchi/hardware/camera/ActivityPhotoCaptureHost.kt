// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import app.vauchi.contract.Event
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Main-thread native capture owner. The byte budget bounds raw input, before Core normalization. */
class ActivityPhotoCaptureHost internal constructor(
    private val activity: () -> ComponentActivity?,
    private val maximumBytes: Int,
    private val io: ExecutorService,
    private val openInput: (File) -> InputStream = ::FileInputStream,
) : PhotoCaptureHost,
    AutoCloseable {
    constructor(activity: () -> ComponentActivity?, maximumBytes: Int) : this(
        activity,
        maximumBytes,
        ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS, SynchronousQueue()) { task ->
            Thread(task, "vauchi-photo-read").apply { isDaemon = true }
        },
    )

    init {
        require(maximumBytes in 1 until Int.MAX_VALUE) { "Invalid photo byte budget" }
    }

    private var active: NativePhotoCapture? = null
    private var closed = false

    override fun capture(
        onResult: (ByteArray?) -> Unit,
        onFailure: (Event) -> Unit,
    ): AutoCloseable {
        requireMainThread()
        val owner = activity()
        if (closed || active != null || owner == null || owner.isFinishing || owner.isDestroyed ||
            !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            onFailure(Event.HardwareUnavailable("camera"))
            return AutoCloseable {}
        }
        var output: File? = null
        val request =
            try {
                val directory = File(owner.cacheDir, "vauchi-camera")
                check(directory.isDirectory || directory.mkdirs())
                val file = File.createTempFile("capture-", ".tmp", directory)
                output = file
                val uri = FileProvider.getUriForFile(owner, "${owner.packageName}.vauchi.hardware.photos", file)
                NativePhotoCapture(owner, file, uri, maximumBytes, io, openInput, onResult, onFailure) {
                    if (active === it) active = null
                }
            } catch (_: Exception) {
                val removed =
                    try {
                        output?.let { !it.exists() || it.delete() } != false
                    } catch (_: Exception) {
                        false
                    }
                onFailure(Event.HardwareError(if (removed) "camera_photo_start_failed" else "camera_photo_cleanup_failed", "camera"))
                return AutoCloseable {}
            }
        active = request
        try {
            owner.lifecycle.addObserver(request)
            if (!request.isClosed) {
                owner.startActivity(
                    Intent(owner, PhotoCaptureActivity::class.java).putExtras(
                        Bundle().apply { putBinder(PhotoCaptureActivity.REQUEST, request) },
                    ),
                )
            }
        } catch (_: Exception) {
            request.finish(error = Event.HardwareError("camera_photo_start_failed", "camera"))
        }
        return request
    }

    override fun close() {
        requireMainThread()
        if (closed) return
        closed = true
        try {
            active?.close()
        } finally {
            active = null
            io.shutdownNow()
        }
    }

    private fun requireMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Photo capture requires main thread" }
    }
}
