// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.motion

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AndroidMotionPort(
    context: Context,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    private class Epoch

    private val application = context.applicationContext
    private val manager = application.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val main = ContextCompat.getMainExecutor(application)
    private val handler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val admission = Any()
    private val epoch = AtomicReference(Epoch())
    private var current: Capture? = null

    fun isAvailable(): Boolean =
        application.packageManager.hasSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER) &&
            manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null

    /** Stop invalidates pending observations before asynchronous OS cleanup. */
    fun execute(command: Command): Boolean =
        synchronized(admission) {
            if (closed.get() || command !in listOf(Command.AccelerometerStart, Command.AccelerometerStop)) return false
            val expected = if (command == Command.AccelerometerStop) Epoch().also(epoch::set) else epoch.get()
            main.execute {
                if (closed.get()) return@execute
                if (command == Command.AccelerometerStart) {
                    if (epoch.get() === expected) start(expected)
                } else {
                    stop()
                }
            }
            true
        }

    private fun start(expected: Epoch) {
        if (current != null) return
        val service = manager
        val sensor = service?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (service == null || sensor == null || !isAvailable()) {
            onEvent(Event.HardwareUnavailable("accelerometer"))
            return
        }
        val capture = Capture(service, sensor, handler, expected, ::report)
        current = capture
        try {
            if (!capture.open()) report(capture, Event.HardwareUnavailable("accelerometer"))
        } catch (_: SecurityException) {
            report(capture, Event.PermissionDenied("accelerometer"))
        } catch (_: Exception) {
            report(capture, Event.HardwareError(error = "accelerometer_start_failed", transport = "accelerometer"))
        }
    }

    private fun report(
        capture: Capture,
        event: Event,
    ) {
        main.execute {
            if (closed.get() || current !== capture || epoch.get() !== capture.epoch) return@execute
            if (event !is Event.AccelerometerData) stop()
            onEvent(event)
        }
    }

    private fun stop() {
        val capture = current
        current = null
        try {
            capture?.close()
        } catch (_: Exception) {
            onEvent(Event.HardwareError(error = "accelerometer_cleanup_failed", transport = "accelerometer"))
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        main.execute { stop() }
    }

    private class Capture(
        private var manager: SensorManager?,
        private val sensor: Sensor,
        private val handler: Handler,
        val epoch: Epoch,
        @Volatile private var onEvent: ((Capture, Event) -> Unit)?,
    ) : SensorEventListener,
        AutoCloseable {
        fun open(): Boolean = manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler) ?: false

        override fun onSensorChanged(event: SensorEvent) {
            val callback = onEvent ?: return
            if (event.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
            val values = event.values
            if (event.timestamp < 0 || values.size < 3 || values.take(3).any { !it.isFinite() }) {
                callback(this, Event.HardwareError(error = "accelerometer_invalid_sample", transport = "accelerometer"))
                return
            }

            fun milliG(axis: Float): Int = (axis / SensorManager.GRAVITY_EARTH * 1000f).toInt()
            callback(
                this,
                Event.AccelerometerData(
                    timestampMs = (event.timestamp / 1_000_000L).toULong(),
                    xMilliG = milliG(values[0]),
                    yMilliG = milliG(values[1]),
                    zMilliG = milliG(values[2]),
                ),
            )
        }

        override fun onAccuracyChanged(
            sensor: Sensor?,
            accuracy: Int,
        ) {}

        override fun close() {
            onEvent = null
            val service = manager
            manager = null
            service?.unregisterListener(this)
        }
    }
}
