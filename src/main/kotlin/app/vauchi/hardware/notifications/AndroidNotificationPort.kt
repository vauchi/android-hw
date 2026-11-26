// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.notifications

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.NotificationSpec
import app.vauchi.contract.NotificationUrgency
import java.util.UUID

/** Channel labels and the explicit app entry point are native application configuration. */
class AndroidNotificationPort(
    context: Context,
    launchIntent: Intent,
    channels: List<NotificationChannel>,
    private val onEvent: (Event) -> Unit,
    channelBindings: Map<String, String> = emptyMap(),
) {
    private val application = context.applicationContext
    private val entry = Intent(launchIntent)
    private val nativeChannels = channels.toList()
    private val bindings = channelBindings.toMap()

    fun execute(command: Command): Boolean {
        if (command !is Command.PostNotification) return false
        try {
            post(command.notification)
        } catch (_: SecurityException) {
            onEvent(Event.PermissionDenied("notifications"))
        } catch (_: Exception) {
            onEvent(Event.HardwareError(error = "notification_post_failed", transport = "notifications"))
        }
        return true
    }

    @SuppressLint("MissingPermission") // Actual OS permission and notification enablement are checked before posting.
    private fun post(prepared: NotificationSpec) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            onEvent(Event.PermissionDenied("notifications"))
            return
        }
        val manager = application.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (manager == null) {
            onEvent(Event.HardwareUnavailable("notifications"))
            return
        }
        if (!manager.areNotificationsEnabled()) {
            onEvent(Event.PermissionDenied("notifications"))
            return
        }
        if (entry.component?.packageName != application.packageName) {
            onEvent(Event.HardwareError(error = "notification_launch_unavailable", transport = "notifications"))
            return
        }
        manager.createNotificationChannels(nativeChannels)
        // Reuse registered native IDs on upgrade so the user's channel settings survive.
        val nativeId = bindings[prepared.channelId] ?: prepared.channelId
        val channel = manager.getNotificationChannel(nativeId)
        if (channel == null) {
            onEvent(Event.HardwareError(error = "notification_channel_unregistered", transport = "notifications"))
            return
        }
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
            onEvent(Event.PermissionDenied("notifications"))
            return
        }
        val intent = Intent(entry)
        prepared.deepLinkUri?.let { intent.setAction(Intent.ACTION_VIEW).setData(Uri.parse(it)) }
        val pending = PendingIntent.getActivity(application, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val priority =
            when (prepared.urgency) {
                NotificationUrgency.Default -> NotificationCompat.PRIORITY_DEFAULT
                NotificationUrgency.High, NotificationUrgency.Urgent -> NotificationCompat.PRIORITY_HIGH
            }
        val notification =
            NotificationCompat
                .Builder(application, nativeId)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(prepared.title)
                .setContentText(prepared.body)
                .setCategory(prepared.categoryId)
                .setPriority(priority)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
        // Android's tag preserves Core's full identity; hashCode would merge distinct IDs.
        manager.notify(prepared.notificationId ?: UUID.randomUUID().toString(), 0, notification)
    }
}
