// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import app.vauchi.hardware.camera.CameraPort
import app.vauchi.hardware.camera.CameraRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.Executor

// Feature: contact_exchange.feature @exchange; sync_updates.feature @sync
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
@LooperMode(LooperMode.Mode.PAUSED)
class ContractFixtureReplayTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val notifications = application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private val entry = ComponentName(application.packageName, "NativeEntry")
    private val nativeChannel = NotificationChannel("existing_updates", "Native channel", NotificationManager.IMPORTANCE_DEFAULT)

    @Before
    fun allowNotifications() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(notifications).setNotificationsEnabled(true)
    }

    @After
    fun closeNativeOwners() {
        owners.forEach(AndroidHardwareExecutor::close)
        notifications.cancelAll()
        main.idle()
    }

    private fun owner(
        camera: CameraPort = CameraPort { _, _ -> AutoCloseable {} },
        withEntry: Boolean = true,
    ): AndroidHardwareExecutor =
        AndroidHardwareExecutor(
            application,
            camera,
            Executor(Runnable::run),
            notificationIntent = if (withEntry) Intent(Intent.ACTION_MAIN).setComponent(entry) else null,
            notificationChannels = listOf(nativeChannel),
            notificationChannelBindings = mapOf("channel" to nativeChannel.id),
            onEvent = events::add,
        ).also(owners::add)

    private fun fixture(name: String): JSONObject {
        val expected =
            when (name) {
                "presentation_contract_v1.json" -> "b9641d8dd68eab55c5528398c7bb5c9d958ecafb1a8c4261f5cb2fe30374fe45"
                "screen_catalog_v1.json" -> "308033374553c9c9b6b5f14878c0a83c0e928e3b0f88bddf3f0f9f4a848c5944"
                else -> error("Unknown released fixture: $name")
            }
        val bytes =
            checkNotNull(javaClass.getResourceAsStream("/contract/$name")) {
                "Released SDK 0.102.0 fixture missing: $name"
            }.use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("Released SDK 0.102.0 fixture changed: $name", expected, digest)
        return JSONObject(String(bytes, Charsets.UTF_8))
    }

    private fun notification(): Command.PostNotification {
        val effects = fixture("presentation_contract_v1.json").getJSONArray("effect_commands")
        assertEquals(1, effects.length())
        return ContractJson.decodeCommand(effects.getJSONObject(0).toString()) as Command.PostNotification
    }

    private fun catalogCommands(name: String): List<Command> {
        val screens = fixture("screen_catalog_v1.json").getJSONArray("screens")
        assertEquals(61, screens.length())
        return buildList {
            for (screenIndex in 0 until screens.length()) {
                val commands = screens.getJSONObject(screenIndex).getJSONArray("commands")
                for (index in 0 until commands.length()) {
                    val value = commands.getJSONObject(index)
                    if (value.has(name)) add(ContractJson.decodeCommand(value.toString()))
                }
            }
        }
    }

    private fun wakeups(): List<Command.ScheduleWakeup> =
        catalogCommands("ScheduleWakeup").map { it as Command.ScheduleWakeup }.also {
            assertEquals(listOf(30000u, 103u), it.map(Command.ScheduleWakeup::delayMillis))
        }

    @Test
    fun releasedNotificationReachesNativeManagerWithPreparedContentAndChannelBinding() {
        assertTrue(owner().execute(notification()))
        val posted = notifications.activeNotifications.single()
        assertEquals("opaque-notification-17", posted.tag)
        assertEquals("existing_updates", posted.notification.channelId)
        assertEquals(
            "Prepared title",
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TITLE)
                .toString(),
        )
        assertEquals(
            "Prepared body",
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TEXT)
                .toString(),
        )
        assertEquals("category", posted.notification.category)
        assertEquals(entry, shadowOf(posted.notification.contentIntent).savedIntent.component)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun releasedNotificationReportsNativeDenialWithoutPosting() {
        shadowOf(notifications).setNotificationsEnabled(false)
        assertTrue(owner().execute(notification()))
        assertEquals(0, notifications.activeNotifications.size)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun releasedNotificationWithoutAnAppEntryReportsUnavailable() {
        assertTrue(owner(withEntry = false).execute(notification()))
        assertEquals(0, notifications.activeNotifications.size)
        assertEquals(listOf(Event.HardwareUnavailable("notifications")), events)
    }

    @Test
    fun releasedWakeupsFireAtTheirExactPreparedMillisecondDelayOnce() {
        for (command in wakeups()) {
            events.clear()
            val executor = owner()
            assertTrue(executor.execute(command))
            main.idleFor(Duration.ofMillis(command.delayMillis.toLong() - 1))
            assertEquals(emptyList<Event>(), events)
            main.idleFor(Duration.ofMillis(1))
            assertEquals(listOf(Event.WakeupFired), events)
            main.idleFor(Duration.ofMinutes(1))
            assertEquals(listOf(Event.WakeupFired), events)
            executor.close()
        }
    }

    @Test
    fun closureCancelsTheReleasedWakeupAndRefusesReacquisition() {
        for (command in wakeups()) {
            val executor = owner()
            assertTrue(executor.execute(command))
            executor.close()
            main.idleFor(Duration.ofMillis(command.delayMillis.toLong()))
            assertEquals(emptyList<Event>(), events)
            assertFalse(executor.execute(command))
        }
    }

    @Test
    fun releasedCameraChoicesReachTheNativePortWithoutChangingPreviewOrPurpose() {
        val requests = mutableListOf<CameraRequest>()
        val executor =
            owner(
                CameraPort { request, _ ->
                    requests.add(request)
                    AutoCloseable {}
                },
            )
        assertTrue(executor.execute(Command.CameraCapture("fixture-preview", CameraPurpose.Photo)))
        val choices = catalogCommands("SwitchCamera").map { it as Command.SwitchCamera }
        assertEquals(listOf(false, true), choices.map(Command.SwitchCamera::useFront))
        for (choice in choices) {
            assertTrue(executor.execute(choice))
            assertEquals(CameraRequest("fixture-preview", CameraPurpose.Photo, choice.useFront), requests.last())
        }
        assertEquals(emptyList<Event>(), events)
    }
}
