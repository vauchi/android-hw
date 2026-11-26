// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.ToastSpec
import app.vauchi.hardware.camera.CameraPort
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareTargetTest {
    @Test
    fun hardwareOwnershipLeavesDisplayCommandsUnhandledWithoutPublishingObservations() {
        val events = mutableListOf<Event>()
        AndroidHardwareExecutor(
            ApplicationProvider.getApplicationContext<Application>(),
            CameraPort { _, _ -> AutoCloseable {} },
            Executor(Runnable::run),
        ) { events.add(it) }.use { owner ->
            val display =
                listOf(
                    Command.RequestPermission("camera"),
                    Command.PickFile(emptyList(), emptyList(), 4uL, "opaque-request", "Core title"),
                    Command.CancelFilePick("opaque-request"),
                    Command.CameraViewport("opaque-preview"),
                    Command.ShowToast(ToastSpec("Core prepared copy")),
                )
            assertEquals(List(display.size) { false }, display.map(owner::execute))
            assertEquals(emptyList<Event>(), events)
        }
    }
}
