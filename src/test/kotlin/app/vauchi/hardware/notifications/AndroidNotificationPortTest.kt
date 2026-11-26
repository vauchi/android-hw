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
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.NotificationSpec
import app.vauchi.contract.NotificationUrgency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidNotificationPortTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val manager = application.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val events = mutableListOf<Event>()
    private val component = ComponentName(application.packageName, application.packageName + ".NativeEntry")
    private val launch = Intent(Intent.ACTION_MAIN).setComponent(component)
    private val channels = listOf(NotificationChannel("opaque-channel", "Native channel label", NotificationManager.IMPORTANCE_DEFAULT))
    private val port = AndroidNotificationPort(application, launch, channels, events::add)

    private fun prepared(
        id: String? = "opaque-replacement-id",
        title: String = "Prepared title é😀",
        urgency: NotificationUrgency = NotificationUrgency.Default,
    ): NotificationSpec =
        NotificationSpec(
            body = "Prepared body; do not parse",
            categoryId = "opaque-category",
            categoryOptions = emptyList(),
            channelId = "opaque-channel",
            deepLinkUri = "vauchi://opaque/path?token=not-for-native-code",
            notificationId = id,
            title = title,
            urgency = urgency,
        )

    @Before
    fun permitNotifications() {
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
    }

    @Test
    fun preparedCopyIdentifiersAndOpaqueDeepLinkReachTheNativeNotification() {
        val input = prepared()
        assertTrue(port.execute(Command.PostNotification(input)))
        val posted = manager.activeNotifications.single()
        assertEquals(input.notificationId, posted.tag)
        assertEquals(input.channelId, posted.notification.channelId)
        assertEquals(input.categoryId, posted.notification.category)
        assertEquals(
            input.title,
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TITLE)
                .toString(),
        )
        assertEquals(
            input.body,
            posted.notification.extras
                .getCharSequence(Notification.EXTRA_TEXT)
                .toString(),
        )
        val intent = shadowOf(posted.notification.contentIntent).savedIntent
        assertEquals(input.deepLinkUri, intent.dataString)
        assertEquals(component, intent.component)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(null, launch.data)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun opaqueReplacementIdsDoNotCollapseThroughJavaStringHashCollisions() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(port.execute(Command.PostNotification(prepared(id = "Aa", title = "first"))))
        assertTrue(port.execute(Command.PostNotification(prepared(id = "BB", title = "second"))))
        assertTrue(port.execute(Command.PostNotification(prepared(id = "Aa", title = "replacement"))))
        val visible =
            manager.activeNotifications.associate {
                it.tag to
                    it.notification.extras
                        .getCharSequence(Notification.EXTRA_TITLE)
                        .toString()
            }
        assertEquals(mapOf("Aa" to "replacement", "BB" to "second"), visible)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun anonymousLegacyNotificationsDoNotReplaceEachOtherAcrossPortRecreation() {
        assertTrue(port.execute(Command.PostNotification(prepared(id = null, title = "first"))))
        val recreated = AndroidNotificationPort(application, launch, channels, events::add)
        assertTrue(recreated.execute(Command.PostNotification(prepared(id = null, title = "second"))))
        assertEquals(
            setOf("first", "second"),
            manager.activeNotifications
                .map {
                    it.notification.extras
                        .getCharSequence(Notification.EXTRA_TITLE)
                        .toString()
                }.toSet(),
        )
        assertEquals(
            2,
            manager.activeNotifications
                .map { it.tag to it.id }
                .toSet()
                .size,
        )
    }

    @Test
    fun closedPreparedUrgenciesMapToAndroidPriorityWithoutCategoryInference() {
        for ((urgency, priority) in listOf(
            NotificationUrgency.Default to Notification.PRIORITY_DEFAULT,
            NotificationUrgency.High to Notification.PRIORITY_HIGH,
            NotificationUrgency.Urgent to Notification.PRIORITY_HIGH,
        )) {
            assertTrue(port.execute(Command.PostNotification(prepared(urgency = urgency))))
            assertEquals(
                priority,
                manager.activeNotifications
                    .single()
                    .notification.priority,
            )
        }
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    @Config(sdk = [35])
    fun missingRuntimePermissionReportsDenialWithoutPostingOrOpeningUi() {
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(port.execute(Command.PostNotification(prepared())))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun systemNotificationDisablementReportsDenial() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertTrue(port.execute(Command.PostNotification(prepared())))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun aUserDisabledChannelIsNotReenabledOrUsedAsASilentSuccessfulPost() {
        val blocked = NotificationChannel("opaque-channel", "Native channel label", NotificationManager.IMPORTANCE_NONE)
        val disabled = AndroidNotificationPort(application, launch, listOf(blocked), events::add)
        assertTrue(disabled.execute(Command.PostNotification(prepared())))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel("opaque-channel").importance)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun noDeepLinkKeepsTheConfiguredNativeAppEntryPoint() {
        assertTrue(port.execute(Command.PostNotification(prepared().copy(deepLinkUri = null))))
        val intent =
            shadowOf(
                manager.activeNotifications
                    .single()
                    .notification.contentIntent,
            ).savedIntent
        assertEquals(component, intent.component)
        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertEquals(null, intent.data)
    }

    @Test
    @Config(sdk = [35])
    fun theOperatingSystemReceivesAnImmutablePendingIntent() {
        assertTrue(port.execute(Command.PostNotification(prepared())))
        assertTrue(
            manager.activeNotifications
                .single()
                .notification.contentIntent.isImmutable,
        )
    }

    @Test
    fun anUnregisteredPreparedChannelCannotSilentlyFallBackToAnotherChannel() {
        assertTrue(port.execute(Command.PostNotification(prepared().copy(channelId = "not-registered"))))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.HardwareError(error = "notification_channel_unregistered", transport = "notifications")), events)
    }

    @Test
    fun nativeConfigurationCanBindAnOpaqueHandleToAnExistingOsChannelId() {
        val retained = NotificationChannel("retained-native-id", "Kept native channel", NotificationManager.IMPORTANCE_DEFAULT)
        val bound =
            AndroidNotificationPort(
                application,
                launch,
                listOf(retained),
                events::add,
                channelBindings =
                    mapOf("opaque-channel" to retained.id),
            )
        assertTrue(bound.execute(Command.PostNotification(prepared())))
        val posted = manager.activeNotifications.single()
        assertEquals(retained.id, posted.notification.channelId)
        assertEquals("opaque-replacement-id", posted.tag)
        assertEquals(null, manager.getNotificationChannel("opaque-channel"))
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun rebindingTheCoreHandleDoesNotEnableTheUsersPreviouslyDisabledNativeChannel() {
        manager.createNotificationChannel(
            NotificationChannel("retained-native-id", "Kept native channel", NotificationManager.IMPORTANCE_NONE),
        )
        val configured = NotificationChannel("retained-native-id", "Kept native channel", NotificationManager.IMPORTANCE_HIGH)
        val bound =
            AndroidNotificationPort(
                application,
                launch,
                listOf(configured),
                events::add,
                channelBindings =
                    mapOf("opaque-channel" to configured.id),
            )
        assertTrue(bound.execute(Command.PostNotification(prepared())))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(configured.id).importance)
        assertEquals(listOf(Event.PermissionDenied("notifications")), events)
    }

    @Test
    fun aBrokenExplicitNativeBindingCannotFallBackToAChannelWithTheSameCoreName() {
        val bound =
            AndroidNotificationPort(
                application,
                launch,
                channels,
                events::add,
                channelBindings =
                    mapOf("opaque-channel" to "missing-native-id"),
            )
        assertTrue(bound.execute(Command.PostNotification(prepared())))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.HardwareError(error = "notification_channel_unregistered", transport = "notifications")), events)
    }

    @Test
    fun anExplicitlyForeignLaunchTargetCannotTurnAnOpaqueLinkIntoAnExternalLaunch() {
        val external = Intent(Intent.ACTION_VIEW).setComponent(ComponentName("other.app", "other.app.Entry"))
        val foreign = AndroidNotificationPort(application, external, channels, events::add)
        assertTrue(foreign.execute(Command.PostNotification(prepared().copy(deepLinkUri = "file:///private/secret"))))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(listOf(Event.HardwareError(error = "notification_launch_unavailable", transport = "notifications")), events)
    }

    @Test
    fun nativeServiceFailureDoesNotExposeItsDescriptionOrPreparedPayload() {
        val unavailable =
            object : ContextWrapper(application) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.NOTIFICATION_SERVICE) throw IllegalStateException("sensitive-native-description")
                    return super.getSystemService(name)
                }
            }
        val failing = AndroidNotificationPort(unavailable, launch, channels, events::add)
        assertTrue(failing.execute(Command.PostNotification(prepared())))
        assertEquals(listOf(Event.HardwareError(error = "notification_post_failed", transport = "notifications")), events)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun unrelatedCommandsAreNotAccepted() {
        assertFalse(port.execute(Command.BleStopScanning))
        assertEquals(0, manager.activeNotifications.size)
        assertEquals(emptyList<Event>(), events)
    }
}
