// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.vauchi.contract.Event
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class NativePhotoCapture(
    private var owner: ComponentActivity?,
    private val output: File,
    val uri: Uri,
    private val maximumBytes: Int,
    private val io: ExecutorService,
    private val openInput: (File) -> InputStream,
    private var onResult: ((ByteArray?) -> Unit)?,
    private var onFailure: ((Event) -> Unit)?,
    private var onClosed: ((NativePhotoCapture) -> Unit)?,
) : Binder(),
    AutoCloseable,
    LifecycleEventObserver {
    private val context = owner!!.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val input = AtomicReference<InputStream?>(null)
    private var proxy: PhotoCaptureActivity? = null
    private var reading = false
    private var future: Future<*>? = null
    val isClosed: Boolean get() = closed.get()

    fun attach(activity: PhotoCaptureActivity): Boolean {
        if (isClosed || proxy != null || reading) return false
        proxy = activity
        return true
    }

    fun selected(success: Boolean) {
        if (isClosed || reading) return
        if (!success) {
            finish()
            return
        }
        reading = true
        try {
            future =
                io.submit {
                    var bytes: ByteArray? = null
                    val failure =
                        try {
                            bytes = readOutput()
                            null
                        } catch (failure: PhotoReadFailure) {
                            Event.HardwareError(failure.code, "camera")
                        } catch (_: Exception) {
                            Event.HardwareError("camera_photo_read_failed", "camera")
                        }
                    if (!isClosed) {
                        main.postAtTime({ finish(bytes, failure) }, this, SystemClock.uptimeMillis())
                        // Cancellation may race with posting a callback that retains photo bytes.
                        if (isClosed) main.removeCallbacksAndMessages(this)
                    }
                }
        } catch (_: Exception) {
            finish(error = Event.HardwareError("camera_photo_read_failed", "camera"))
        }
    }

    private fun readOutput(): ByteArray {
        if (output.length() > maximumBytes) throw PhotoReadFailure("camera_photo_too_large")
        return openInput(output).use { stream ->
            input.set(stream)
            try {
                val buffer = ByteArray(minOf(8192, maximumBytes + 1))
                val result = ByteArrayOutputStream(minOf(8192, maximumBytes))
                while (true) {
                    if (isClosed || Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val count = stream.read(buffer, 0, minOf(buffer.size, maximumBytes - result.size() + 1))
                    if (count == -1) break
                    if (count > maximumBytes - result.size()) throw PhotoReadFailure("camera_photo_too_large")
                    result.write(buffer, 0, count)
                }
                if (result.size() == 0) throw PhotoReadFailure("camera_photo_empty")
                result.toByteArray()
            } finally {
                input.compareAndSet(stream, null)
            }
        }
    }

    fun detached(activity: PhotoCaptureActivity) {
        if (proxy !== activity) return
        proxy = null
        if (!isClosed && !activity.isChangingConfigurations && !reading) {
            finish(error = Event.HardwareUnavailable("camera"))
        }
    }

    fun finish(
        bytes: ByteArray? = null,
        error: Event? = null,
    ) {
        if (isClosed) return
        val result = onResult
        val failure = onFailure
        try {
            close()
        } catch (_: Exception) {
            failure?.invoke(Event.HardwareError("camera_photo_cleanup_failed", "camera"))
            return
        }
        if (error == null) result?.invoke(bytes) else failure?.invoke(error)
    }

    override fun onStateChanged(
        source: LifecycleOwner,
        event: Lifecycle.Event,
    ) {
        if (event == Lifecycle.Event.ON_DESTROY) finish(error = Event.HardwareUnavailable("camera"))
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Photo capture requires main thread" }
        if (!closed.compareAndSet(false, true)) return
        onResult = null
        onFailure = null
        owner?.lifecycle?.removeObserver(this)
        owner = null
        future?.cancel(true)
        future = null
        main.removeCallbacksAndMessages(this)
        val activity = proxy
        proxy = null
        var failed = false

        fun dispose(action: () -> Unit) {
            try {
                action()
            } catch (_: Exception) {
                failed = true
            }
        }
        dispose { input.getAndSet(null)?.close() }
        dispose { activity?.dismissChild() }
        dispose { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        dispose { check(!output.exists() || output.delete()) }
        val notify = onClosed
        onClosed = null
        notify?.invoke(this)
        check(!failed) { "Photo capture cleanup failed" }
    }
}

private class PhotoReadFailure(
    val code: String,
) : Exception()
