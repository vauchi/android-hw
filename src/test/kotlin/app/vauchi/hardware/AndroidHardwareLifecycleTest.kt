// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.hardware.camera.CameraPort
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

// Feature: contact_exchange.feature @exchange
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareLifecycleTest {
    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private val host = Host()
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()
    private var releases = 0
    private var releasedOnMain: Boolean? = null
    private var emit: ((Event) -> Unit)? = null
    private var accept = true
    private val owner =
        AndroidHardwareExecutor(
            ApplicationProvider.getApplicationContext<Application>(),
            CameraPort { _, callback ->
                emit = callback
                AutoCloseable {
                    releases++
                    releasedOnMain = Looper.myLooper() == Looper.getMainLooper()
                }
            },
            Executor(Runnable::run),
        ) { if (accept) events.add(it) else false }

    private fun capture() = Command.CameraCapture("native-preview", CameraPurpose.Photo)

    private fun create() = host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

    private fun destroy() = host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)

    @After
    fun release() {
        owner.close()
        main.idle()
    }

    @Test
    fun destroyingTheHostClosesCaptureAndFencesPendingNativeObservations() {
        create()
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.execute(capture()))
        assertTrue(owner.execute(Command.ScheduleWakeup(0u, 10u, 0u, 0u, 0u)))
        destroy()
        emit!!(Event.ImagePickCancelled)
        main.idleFor(Duration.ofMillis(20))
        assertEquals(1, releases)
        assertEquals(true, releasedOnMain)
        assertEquals(emptyList<Event>(), events)
        assertFalse(owner.execute(capture()))
        assertFalse(owner.reportCapabilities())
        assertFalse(owner.startNetworkCostObservation())
    }

    @Test
    fun stopAndResumeLeaveCoreAndTheNativePortsInControlOfBackgroundPolicy() {
        create()
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.execute(capture()))
        host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        assertEquals(0, releases)
        assertTrue(owner.execute(Command.SaveRestorableState("opaque background state")))
        host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        emit!!(Event.ImagePickCancelled)
        assertEquals(listOf(Event.ImagePickCancelled), events)
        assertEquals("opaque background state", owner.readRestorableState())
    }

    @Test
    fun anAlreadyDestroyedHostClosesTheOwnerWithoutAcquiringNativeWork() {
        create()
        destroy()
        assertFalse(owner.bindToLifecycle(host.lifecycle))
        assertFalse(owner.execute(capture()))
        assertEquals(0, releases)
        assertEquals(0, host.lifecycle.observerCount)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun aClosedOwnerDoesNotRetainANewHost() {
        create()
        owner.close()
        assertFalse(owner.bindToLifecycle(host.lifecycle))
        assertEquals(0, host.lifecycle.observerCount)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun repeatedBindingIsIdempotentAndManualCloseDetachesFromTheHost() {
        create()
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertEquals(1, host.lifecycle.observerCount)
        assertTrue(owner.execute(capture()))
        owner.close()
        main.idle()
        assertEquals(0, host.lifecycle.observerCount)
        destroy()
        assertEquals(1, releases)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun aSecondLiveHostCannotTakeOwnershipFromTheFirst() {
        create()
        val other = Host()
        other.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertFalse(owner.bindToLifecycle(other.lifecycle))
        assertEquals(0, other.lifecycle.observerCount)
        other.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        assertTrue(owner.execute(capture()))
        destroy()
        assertFalse(owner.execute(capture()))
        main.idle()
        assertEquals(1, releases)
    }

    @Test
    fun admissionRefusalAlsoDetachesNativeLifecycleOwnership() {
        create()
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.execute(capture()))
        accept = false
        emit!!(Event.ImagePickCancelled)
        main.idle()
        assertEquals(0, host.lifecycle.observerCount)
        assertEquals(1, releases)
        assertEquals(emptyList<Event>(), events)
        assertFalse(owner.execute(capture()))
    }

    @Test
    fun workerClosureFencesImmediatelyAndDetachesOnTheMainOwner() {
        create()
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.execute(capture()))
        val worker = Thread(owner::close)
        worker.start()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertFalse(owner.execute(capture()))
        emit!!(Event.ImagePickCancelled)
        main.idle()
        assertEquals(0, host.lifecycle.observerCount)
        assertEquals(1, releases)
        assertEquals(true, releasedOnMain)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun lifecycleRegistrationRequiresTheAndroidMainOwnerWithoutClosingIt() {
        create()
        var failure: Throwable? = null
        val worker =
            Thread {
                try {
                    owner.bindToLifecycle(host.lifecycle)
                } catch (error: Throwable) {
                    failure = error
                }
            }
        worker.start()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertEquals(IllegalStateException::class.java, failure?.javaClass)
        assertEquals(0, host.lifecycle.observerCount)
        assertTrue(owner.bindToLifecycle(host.lifecycle))
        assertTrue(owner.execute(capture()))
    }
}
