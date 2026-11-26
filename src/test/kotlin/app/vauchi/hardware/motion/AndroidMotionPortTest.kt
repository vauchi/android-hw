// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.motion

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidMotionPortTest {
    private enum class Operation { Start, Stop, Read, Close }

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensors = shadowOf(manager)
    private val main = shadowOf(Looper.getMainLooper())
    private val accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
    private val events = mutableListOf<Event>()
    private val port = AndroidMotionPort(context, events::add)

    @Before
    fun addAccelerometer() {
        sensors.addSensor(accelerometer)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_SENSOR_ACCELEROMETER, true)
    }

    private fun sample(
        sensor: Sensor = accelerometer,
        timestamp: Long = 1_234_567_890,
        values: FloatArray = floatArrayOf(SensorManager.GRAVITY_EARTH, -SensorManager.GRAVITY_EARTH / 2, 0f),
    ): SensorEvent =
        SensorEventBuilder
            .newBuilder()
            .setSensor(sensor)
            .setTimestamp(timestamp)
            .setValues(values)
            .build()

    @Test
    fun readingsUseMonotonicMillisecondsAndRawMilliGWithoutAFrontendThreshold() {
        assertEquals(true, port.isAvailable())
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(1, sensors.listeners.size)
        sensors.sendSensorEventToListeners(sample())
        sensors.sendSensorEventToListeners(
            sample(timestamp = 2_000_000_000, values = floatArrayOf(SensorManager.GRAVITY_EARTH * 16, 0f, 0f)),
        )
        main.idle()

        assertEquals(
            listOf(
                Event.AccelerometerData(1234uL, 1000, -500, 0),
                Event.AccelerometerData(2000uL, 16000, 0, 0),
            ),
            events,
        )
        port.close()
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
    }

    @Test
    fun startsAndStopsAreIdempotentAndDoNotHandleOtherCommands() {
        assertEquals(false, port.execute(Command.LocationRequest(1000u)))
        assertEquals(true, port.execute(Command.AccelerometerStart))
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(1, sensors.listeners.size)
        assertEquals(true, port.execute(Command.AccelerometerStop))
        assertEquals(true, port.execute(Command.AccelerometerStop))
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun staleSensorCallbacksCannotEnterAReplacementStream() {
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        val old = sensors.listeners.single()
        assertEquals(true, port.execute(Command.AccelerometerStop))
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        old.onSensorChanged(sample(timestamp = 9_000_000_000))
        sensors.sendSensorEventToListeners(sample())
        main.idle()

        assertEquals(listOf(Event.AccelerometerData(1234uL, 1000, -500, 0)), events)
        port.close()
        main.idle()
        old.onSensorChanged(sample())
        main.idle()
        assertEquals(listOf(Event.AccelerometerData(1234uL, 1000, -500, 0)), events)
        assertEquals(emptyList<Any>(), sensors.listeners)
        assertEquals(false, port.execute(Command.AccelerometerStart))
    }

    @Test
    fun missingSensorsAndRegistrationFailureHaveExplicitUnavailableOutcomes() {
        sensors.removeSensor(accelerometer)
        assertEquals(false, port.isAvailable())
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(listOf(Event.HardwareUnavailable("accelerometer")), events)
        assertEquals(emptyList<Any>(), sensors.listeners)

        events.clear()
        sensors.addSensor(accelerometer)
        sensors.setForceListenersToFail(true)
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(listOf(Event.HardwareUnavailable("accelerometer")), events)
        assertEquals(emptyList<Any>(), sensors.listeners)
        sensors.setForceListenersToFail(false)
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(1, sensors.listeners.size)
        port.close()
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
    }

    @Test
    fun malformedNativeReadingsTerminateWithoutEmittingMotionData() {
        for (bad in listOf(
            sample(values = floatArrayOf(1f)),
            sample(values = floatArrayOf(Float.NaN, 0f, 0f)),
            sample(values = floatArrayOf(0f, Float.POSITIVE_INFINITY, 0f)),
            sample(timestamp = -1),
        )) {
            events.clear()
            assertEquals(true, port.execute(Command.AccelerometerStart))
            main.idle()
            assertEquals(1, sensors.listeners.size)
            sensors.sendSensorEventToListeners(bad)
            main.idle()
            assertEquals(listOf(Event.HardwareError(error = "accelerometer_invalid_sample", transport = "accelerometer")), events)
            assertEquals(emptyList<Any>(), sensors.listeners)
        }
    }

    @Test
    fun unrelatedSensorsCannotProduceAccelerometerEvents() {
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        val listener = sensors.listeners.single()
        listener.onSensorChanged(sample(sensor = ShadowSensor.newInstance(Sensor.TYPE_LIGHT)))
        main.idle()
        assertEquals(emptyList<Event>(), events)
        assertEquals(1, sensors.listeners.size)
        port.close()
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
    }

    @Test
    fun closingBeforeQueuedStartWorkNeverRegistersASensor() {
        assertEquals(true, port.execute(Command.AccelerometerStart))
        port.close()
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
        assertEquals(emptyList<Event>(), events)
        assertEquals(false, port.execute(Command.AccelerometerStart))
    }

    @Test
    fun stopInvalidatesAnObservationAlreadyQueuedForDelivery() {
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        sensors.sendSensorEventToListeners(sample())
        assertEquals(true, port.execute(Command.AccelerometerStop))
        main.idle()

        assertEquals(emptyList<Event>(), events)
        assertEquals(emptyList<Any>(), sensors.listeners)
    }

    @Test
    fun stopCancelsAcquisitionThatHasNotReachedTheMainThread() {
        sensors.removeSensor(accelerometer)
        assertEquals(true, port.execute(Command.AccelerometerStart))
        assertEquals(true, port.execute(Command.AccelerometerStop))
        main.idle()
        assertEquals(emptyList<Event>(), events)
        assertEquals(emptyList<Any>(), sensors.listeners)

        sensors.addSensor(accelerometer)
        assertEquals(true, port.execute(Command.AccelerometerStart))
        main.idle()
        assertEquals(1, sensors.listeners.size)
        port.close()
        main.idle()
        assertEquals(emptyList<Any>(), sensors.listeners)
    }

    @Test
    fun randomCommandSequencesPreserveSingleOwnershipAndTerminalClose() =
        runBlocking<Unit> {
            checkAll(100, Arb.list(Arb.enum<Operation>(), 1..40)) { operations ->
                val observed = mutableListOf<Event>()
                val expected = mutableListOf<Event>()
                val stream = AndroidMotionPort(context, observed::add)
                var active = false
                var closed = false
                try {
                    for (operation in operations) {
                        when (operation) {
                            Operation.Start -> {
                                assertEquals(!closed, stream.execute(Command.AccelerometerStart))
                                if (!closed) active = true
                            }

                            Operation.Stop -> {
                                assertEquals(!closed, stream.execute(Command.AccelerometerStop))
                                active = false
                            }

                            Operation.Read -> {
                                sensors.sendSensorEventToListeners(sample())
                                if (active) expected.add(Event.AccelerometerData(1234uL, 1000, -500, 0))
                            }

                            Operation.Close -> {
                                stream.close()
                                active = false
                                closed = true
                            }
                        }
                        main.idle()
                        assertEquals(if (active) 1 else 0, sensors.listeners.size)
                        assertEquals(expected, observed)
                    }
                    stream.close()
                    main.idle()
                    assertEquals(emptyList<Any>(), sensors.listeners)
                    assertEquals(expected, observed)
                } finally {
                    try {
                        stream.close()
                        main.idle()
                    } finally {
                        // CC-09: shrinking must not inherit a listener leaked by a different failing case.
                        sensors.listeners.toList().forEach(manager::unregisterListener)
                    }
                }
            }
        }
}
