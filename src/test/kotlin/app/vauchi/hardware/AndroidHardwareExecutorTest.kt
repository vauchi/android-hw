// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.camera.CameraPort
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange; security.feature @auth
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareExecutorTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()
    private val delivery = ArrayDeque<Runnable>()
    private val eventExecutor = Executor(delivery::addLast)
    private var cameraCallback: ((Event) -> Unit)? = null
    private var cameraReleases = 0
    private var cameraReleasedOnMain: Boolean? = null
    private var accept = true
    private var onAccepted: () -> Unit = {}
    private val camera =
        CameraPort { _, emit ->
            cameraCallback = emit
            AutoCloseable {
                cameraReleases++
                cameraReleasedOnMain = Looper.myLooper() == Looper.getMainLooper()
            }
        }
    private val executor =
        AndroidHardwareExecutor(application, camera, eventExecutor) { event ->
            if (accept) {
                events.add(event)
                onAccepted()
            }
            accept
        }

    @After
    fun release() = executor.close()

    private fun capture() = Command.CameraCapture("preview", CameraPurpose.Photo)

    private fun wake(delay: UInt) = Command.ScheduleWakeup(0u, delay, 0u, 0u, 0u)

    private fun drain() {
        while (delivery.isNotEmpty()) delivery.removeFirst().run()
    }

    @Test
    fun closingFromANativeWorkerFencesImmediatelyAndReleasesOnTheMainOwner() {
        assertTrue(executor.execute(capture()))
        val worker = Thread { executor.close() }
        worker.start()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertFalse(executor.execute(capture()))
        main.idle()
        assertEquals(1, cameraReleases)
        assertEquals(true, cameraReleasedOnMain)
    }

    @Test
    fun nativeObservationIsAdmittedBeforeHostDispatchScheduling() {
        assertTrue(executor.execute(capture()))
        cameraCallback!!(Event.ImagePickCancelled)
        assertEquals(listOf(Event.ImagePickCancelled), events)
        executor.close()
        drain()
        assertEquals(listOf(Event.ImagePickCancelled), events)
    }

    @Test
    fun admissionExceptionTerminatesNativeResourcesWithoutLeakingPayloads() {
        assertTrue(executor.execute(capture()))
        onAccepted = { throw IllegalStateException("private OS data") }
        cameraCallback!!(Event.ImagePickCancelled)
        drain()
        assertEquals(1, cameraReleases)
        assertFalse(executor.execute(capture()))
        assertEquals(listOf(Event.ImagePickCancelled), events)
    }

    @Test
    fun cameraObservationsUseTheSameTypedDeliveryAndReleaseNativeCapture() =
        runBlocking {
            assertTrue(executor.execute(capture()))
            cameraCallback!!(Event.ImagePickCancelled)
            drain()
            assertEquals(listOf(Event.ImagePickCancelled), events)
            assertEquals(1, cameraReleases)
        }

    @Test
    fun closeReleasesCaptureCancelsWakeupAndRejectsLateObservations() =
        runBlocking {
            assertTrue(executor.execute(capture()))
            assertTrue(executor.execute(wake(10u)))
            executor.close()
            executor.close()
            cameraCallback!!(Event.ImagePickCancelled)
            main.idleFor(Duration.ofMillis(20))
            drain()
            assertEquals(1, cameraReleases)
            assertEquals(emptyList<Event>(), events)
            assertFalse(executor.execute(wake(0u)))
        }

    @Test
    fun refusedEventAdmissionTerminatesOwnedNativeWork() =
        runBlocking {
            assertTrue(executor.execute(capture()))
            assertTrue(executor.execute(wake(1u)))
            accept = false
            main.idleFor(Duration.ofMillis(2))
            drain()
            assertEquals(1, cameraReleases)
            assertFalse(executor.execute(capture()))
            cameraCallback!!(Event.ImagePickCancelled)
            drain()
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun acceptedEventCanCloseItsExecutorBeforeAnotherCommand() =
        runBlocking {
            assertTrue(executor.execute(capture()))
            onAccepted = executor::close
            assertTrue(executor.execute(wake(0u)))
            main.idle()
            drain()
            assertEquals(listOf(Event.WakeupFired), events)
            assertEquals(1, cameraReleases)
            assertFalse(executor.execute(capture()))
        }

    @Test
    fun locationRequestCannotReportAfterOwnerCloses() =
        runBlocking {
            assertTrue(executor.execute(Command.LocationRequest(100u)))
            executor.close()
            main.idleFor(Duration.ofMillis(200))
            drain()
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun opaqueRestorableStateSurvivesExecutorRecreation() =
        runBlocking {
            val state = "opaque\u0000value\n\uD83D\uDD12"
            assertTrue(executor.execute(Command.SaveRestorableState(state)))
            executor.close()
            AndroidHardwareExecutor(application, camera, eventExecutor) { true }.use { next ->
                assertEquals(state, next.readRestorableState())
            }
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun unknownCommandsRemainUnhandledForTheOwner() =
        runBlocking {
            assertFalse(executor.execute(Command.ReloadTheme))
            assertEquals(emptyList<Event>(), events)
        }

    @Test
    fun locationDenialIsAnObservationRatherThanAShellPermissionPrompt() =
        runBlocking {
            shadowOf(
                application,
            ).denyPermissions(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION)
            assertTrue(executor.execute(Command.LocationRequest(100u)))
            main.idle()
            drain()
            assertEquals(listOf(Event.PermissionDenied("location")), events)
        }
}
