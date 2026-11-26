// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.notifications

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
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.NotificationSpec
import app.vauchi.contract.NotificationUrgency
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.Executor

// Feature: sync_updates.feature @sync
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareNotificationTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val manager = application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val component = ComponentName(application.packageName, "NativeEntry")
    private val launch = Intent(Intent.ACTION_MAIN).setComponent(component)
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private val channel = NotificationChannel("vauchi_updates", "Existing native label", NotificationManager.IMPORTANCE_DEFAULT)
    private var accept = true

    @Before
    fun allowNotifications() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun owner(intent: Intent? = launch): AndroidHardwareExecutor =
        AndroidHardwareExecutor(
            application,
            CameraPort { _, _ -> AutoCloseable {} },
            Executor(Runnable::run),
            notificationIntent = intent,
            notificationChannels = listOf(channel),
            notificationChannelBindings = mapOf("updates" to channel.id),
            onEvent = { if (accept) events.add(it) else false },
        ).also(owners::add)

    private fun prepared() =
        Command.PostNotification(
            NotificationSpec(
                body = "Core prepared body",
                categoryId = "prepared-category",
                categoryOptions = emptyList(),
                channelId = "updates",
                deepLinkUri = "vauchi://opaque/entry",
                notificationId = "Core opaque replacement handle",
                title = "Core prepared title",
                urgency = NotificationUrgency.High,
            ),
        )

    @Test
    fun preparedNotificationUsesConfiguredLegacyChannelAndExplicitAppEntry() {
        val input = prepared()
        assertTrue(owner().execute(input))
        val posted = manager.activeNotifications.single()
        assertEquals(channel.id, posted.notification.channelId)
        assertEquals(input.notification.notificationId, posted.tag)
        assertEquals(
            input.notification.title,
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TITLE)
                .toString(),
        )
        assertEquals(
            input.notification.body,
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TEXT)
                .toString(),
        )
        val tap = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(component, tap.component)
        assertEquals(input.notification.deepLinkUri, tap.dataString)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun userDisabledLegacyChannelRemainsDisabledThroughSharedOwnership() {
        manager.createNotificationChannel(NotificationChannel(channel.id, "Existing disabled channel", NotificationManager.IMPORTANCE_NONE))
        assertTrue(owner().execute(prepared()))
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(channel.id).importance)
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun missingNativeLaunchHostReportsUnavailableWithoutPosting() {
        assertTrue(owner(intent = null).execute(prepared()))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.HardwareUnavailable("notifications")), events)
    }

    @Test
    fun closedOwnerRejectsPostWithoutCreatingChannelsOrNotifications() {
        val executor = owner()
        executor.close()
        assertFalse(executor.execute(prepared()))
        assertEquals(null, manager.getNotificationChannel(channel.id))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun refusingAnOsDenialClosesAdmissionForOtherPreparedCommands() {
        shadowOf(manager).setNotificationsEnabled(false)
        val executor = owner()
        accept = false
        assertTrue(executor.execute(prepared()))
        assertFalse(executor.execute(Command.SaveRestorableState("not acquired")))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun foreignAppLaunchConfigurationIsRejectedByTheProductionPort() {
        val foreign = Intent().setComponent(ComponentName("other.package", "OtherEntry"))
        assertTrue(owner(foreign).execute(prepared()))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.HardwareError("notification_launch_unavailable", "notifications")), events)
    }

    @Test
    fun laterMutatingTheCallersIntentDoesNotRedirectNotificationTaps() {
        val executor = owner()
        launch.component = ComponentName("other.package", "OtherEntry")
        assertTrue(executor.execute(prepared()))
        val posted = manager.activeNotifications.single()
        assertEquals(component, shadowOf(posted.notification.contentIntent).savedIntent.component)
    }

    @Test
    fun asyncEntryPointUsesTheSameNotificationPort() =
        runBlocking {
            assertTrue(owner().executeAsync(prepared()))
            assertEquals(1, manager.activeNotifications.size)
            assertEquals(
                channel.id,
                manager.activeNotifications
                    .single()
                    .notification.channelId,
            )
            assertEquals(emptyList<Event>(), events)
        }
}
