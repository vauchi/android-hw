// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.probe

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.SurfaceView
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.ActivityPhotoCaptureHost
import app.vauchi.hardware.camera.AndroidCameraBackend
import app.vauchi.hardware.camera.PreviewCameraPort
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Command-driven diagnostic consumer; no Core engine or protocol decisions. */
class HardwareProbeActivity : FragmentActivity() {
    // Bound probe observations while the instrumentation thread waits (#773).
    private val observations = ArrayBlockingQueue<Event>(1)

    @Volatile
    private var accepting = false

    @Volatile
    private var executor: AndroidHardwareExecutor? = null

    private lateinit var photos: ActivityPhotoCaptureHost
    lateinit var previews: PreviewCameraPort<SurfaceView>
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accepting = true
        photos = ActivityPhotoCaptureHost({ this }, 1024 * 1024)
        previews =
            PreviewCameraPort(
                AndroidCameraBackend(this, { this }, photos) { failure ->
                    if (!admit(failure)) executor?.close()
                },
            )
        executor =
            AndroidHardwareExecutor(
                this,
                previews,
                ContextCompat.getMainExecutor(this),
                notificationIntent = Intent(this, HardwareProbeActivity::class.java),
                notificationChannels =
                    listOf(
                        NotificationChannel("vauchi_probe", "Native probe", NotificationManager.IMPORTANCE_DEFAULT),
                    ),
                notificationChannelBindings = mapOf("channel" to "vauchi_probe"),
                onEvent = ::admit,
            ).also { check(it.bindToLifecycle(lifecycle)) }
    }

    fun execute(command: Command): Boolean = executor?.execute(command) ?: false

    fun pollObservation(): Event? = observations.poll()

    fun awaitObservation(timeoutMillis: Long): Event? {
        require(timeoutMillis in 1..5000) { "Timeout must be 1..5000 ms" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "Wait on the instrumentation thread" }
        if (!accepting) return observations.poll()
        return observations.poll(timeoutMillis, TimeUnit.MILLISECONDS)
    }

    private fun admit(event: Event): Boolean {
        if (!accepting) return false
        return observations.offer(event).also { if (!it) accepting = false }
    }

    override fun onDestroy() {
        accepting = false
        try {
            executor?.close()
        } finally {
            executor = null
            try {
                if (::photos.isInitialized) photos.close()
            } finally {
                observations.clear()
                super.onDestroy()
            }
        }
    }
}
