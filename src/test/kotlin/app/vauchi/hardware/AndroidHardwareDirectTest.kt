// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.Event
import app.vauchi.hardware.camera.CameraPort
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange — public direct command routing and lifetime.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareDirectTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val events = mutableListOf<Event>()
    private var accept = true
    private val owner =
        AndroidHardwareExecutor(application, CameraPort { _, _ -> AutoCloseable { } }, Executor(Runnable::run)) {
            if (accept) events.add(it)
            accept
        }
    private val command = Command.DirectSend(DirectEndpoint(0u, "127.0.0.1", 0u, 43210u, "_prepared._tcp."), true, listOf(3u))

    private fun drain() = shadowOf(Looper.getMainLooper()).idle()

    @After fun close() {
        owner.close()
        drain()
    }

    @Test fun validatesAndHandlesThePreparedCommandThroughThePublicOwner() {
        assertTrue(owner.execute(command.copy(payload = emptyList())))
        assertEquals(listOf(Event.HardwareError("direct_invalid_preparation", "Direct")), events)
    }

    @Test fun aPreparedZeroConnectionDeadlineProducesOneTypedTimeout() {
        assertTrue(owner.execute(command))
        drain()
        assertEquals(listOf(Event.HardwareError("direct_io_timeout", "Direct")), events)
    }

    @Test fun closeFencesPendingNativeDirectDelivery() {
        assertTrue(owner.execute(command))
        owner.close()
        drain()
        assertTrue(events.isEmpty())
        assertFalse(owner.execute(command))
    }

    @Test fun refusedDirectEventAdmissionClosesTheHardwareOwner() {
        accept = false
        assertTrue(owner.execute(command.copy(payload = emptyList())))
        assertFalse(owner.execute(command))
        drain()
        assertEquals(emptyList<Event>(), events)
    }
}
