// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.core.content.ContextCompat

internal class DirectDiscoveryUnavailableException : IllegalStateException("direct_discovery_unavailable")

internal class AndroidNsdMulticast(
    context: Context,
    private val slots: DirectNsdSlots,
    private val cleanupSignal: DirectCleanupSignal,
) : AutoCloseable {
    private val application = context.applicationContext
    private val guard = Any()
    private var ticket: DirectNsdSlot.Ticket? = null
    private var lock: WifiManager.MulticastLock? = null
    private var started = false
    private var closed = false
    private var cleanupFailed = false

    fun start(): Boolean {
        try {
            return synchronized(guard) {
                if (closed || started) return@synchronized false
                started = true
                if (Build.VERSION.SDK_INT >= 34 ||
                    Build.VERSION.SDK_INT == 33 && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7
                ) {
                    return@synchronized true
                }
                if (ContextCompat.checkSelfPermission(application, Manifest.permission.CHANGE_WIFI_MULTICAST_STATE) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    throw SecurityException("direct_discovery_denied")
                }
                ticket = slots.multicast.acquire() ?: return@synchronized false
                val wifi = application.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: throw DirectDiscoveryUnavailableException()
                if (closed) return@synchronized false
                val created = wifi.createMulticastLock("vauchi-direct-mdns")
                if (closed) return@synchronized false
                lock = created
                created.setReferenceCounted(false)
                created.acquire()
                true
            }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    override fun close() =
        synchronized(guard) {
            if (!closed) {
                closed = true
                val owned = lock.also { lock = null }
                val reservation = ticket.also { ticket = null }
                try {
                    if (owned?.isHeld == true) owned.release()
                    if (owned?.isHeld == true) throw DirectDiscoveryCleanupException()
                    reservation?.finish()
                } catch (_: Exception) {
                    cleanupFailed = true
                    reservation?.markCleanupFailure()
                    cleanupSignal.failed()
                }
            }
            if (cleanupFailed) throw DirectDiscoveryCleanupException()
        }
}
