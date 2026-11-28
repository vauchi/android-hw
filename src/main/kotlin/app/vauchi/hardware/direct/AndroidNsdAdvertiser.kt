// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.core.content.ContextCompat
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.UUID

internal class AndroidNsdAdvertiser(
    context: Context,
    request: NativeDirectRequest,
    private val port: Int,
    private val slots: DirectNsdSlots = DirectNsdSlots.process,
    private val cleanupSignal: DirectCleanupSignal,
    private val onFailure: (DirectDiscoveryFailure) -> Unit,
) : DirectDiscoverySession {
    init {
        require(port in 1..65535) { "direct_listener_unbound" }
    }

    private val application = context.applicationContext
    private val serviceType =
        request.serviceType
            .lowercase(Locale.ROOT)
            .removeSuffix(".")
            .removeSuffix(".local") + "."
    private val instance = UUID.randomUUID().toString()
    private val guard = Any()
    private var manager: NsdManager? = null
    private var listener: NsdManager.RegistrationListener? = null
    private var reservation: DirectNsdSlot.Ticket? = null
    private val multicast = AndroidNsdMulticast(application, slots, cleanupSignal)
    private var nativeCalled = false
    private var started = false
    private var closed = false
    private var cleanupFailed = false
    private var cleanupNotified = false
    private var ordinaryNotified = false
    private var pendingFailure: DirectDiscoveryFailure? = null

    override fun start(): Boolean {
        try {
            return synchronized(guard) {
                if (closed || started) return@synchronized false
                started = true
                try {
                    checkPermission(Manifest.permission.INTERNET)
                    val service =
                        application.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: throw DirectDiscoveryUnavailableException()
                    if (closed) return@synchronized false
                    manager = service
                    val ticket = slots.registration.acquire() ?: return@synchronized false
                    reservation = ticket
                    if (!multicast.start()) {
                        release()
                        return@synchronized false
                    }
                    val callback = NativeRegistration(WeakReference(this), ticket, cleanupSignal)
                    listener = callback
                    val info =
                        NsdServiceInfo().apply {
                            serviceName = instance
                            serviceType = this@AndroidNsdAdvertiser.serviceType
                            port = this@AndroidNsdAdvertiser.port
                        }
                    nativeCalled = true
                    service.registerService(info, NsdManager.PROTOCOL_DNS_SD, callback)
                    !closed
                } catch (error: DirectDiscoveryCleanupException) {
                    recordCleanup()
                    release()
                    throw error
                } catch (_: SecurityException) {
                    fail(DirectDiscoveryFailure.Denied)
                    false
                } catch (_: DirectDiscoveryUnavailableException) {
                    fail(DirectDiscoveryFailure.Unavailable)
                    false
                } catch (_: Exception) {
                    fail(DirectDiscoveryFailure.Io)
                    false
                }
            }
        } finally {
            flushFailure()
        }
    }

    private fun checkPermission(permission: String) {
        if (ContextCompat.checkSelfPermission(application, permission) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("direct_discovery_denied")
        }
    }

    private fun recordCleanup() {
        cleanupFailed = true
        reservation?.markCleanupFailure()
        cleanupSignal.failed()
        if (!cleanupNotified) pendingFailure = DirectDiscoveryFailure.Cleanup
    }

    private fun fail(reason: DirectDiscoveryFailure) {
        synchronized(guard) {
            if (reason == DirectDiscoveryFailure.Cleanup) {
                recordCleanup()
            } else if (!closed && !ordinaryNotified && pendingFailure == null) {
                pendingFailure = reason
            }
            release()
        }
        flushFailure()
    }

    private fun flushFailure() {
        if (Thread.holdsLock(guard)) return
        val reason =
            synchronized(guard) {
                pendingFailure?.also {
                    pendingFailure = null
                    if (it == DirectDiscoveryFailure.Cleanup) cleanupNotified = true else ordinaryNotified = true
                }
            }
        if (reason != null) onFailure(reason)
    }

    private fun release() {
        if (closed) return
        closed = true
        val ticket = reservation
        val callback = listener
        val service = manager
        if (!nativeCalled) {
            ticket?.finish()
        } else if (ticket?.isCurrent() == true && callback != null && service != null) {
            try {
                service.unregisterService(callback)
            } catch (_: IllegalArgumentException) {
                // Android defines this as an already absent listener.
                ticket.finish()
            } catch (_: Exception) {
                recordCleanup()
            }
        }
        try {
            multicast.close()
        } catch (_: Exception) {
            recordCleanup()
        }
        reservation = null
        listener = null
        manager = null
    }

    override fun close() {
        try {
            synchronized(guard) {
                release()
                if (cleanupFailed) throw DirectDiscoveryCleanupException()
            }
        } finally {
            flushFailure()
        }
    }

    private class NativeRegistration(
        private val owner: WeakReference<AndroidNsdAdvertiser>,
        private val ticket: DirectNsdSlot.Ticket,
        private val cleanupSignal: DirectCleanupSignal,
    ) : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) = Unit

        override fun onRegistrationFailed(
            info: NsdServiceInfo,
            errorCode: Int,
        ) {
            if (ticket.finish()) owner.get()?.fail(DirectDiscoveryFailure.Io)
        }

        override fun onServiceUnregistered(info: NsdServiceInfo) {
            ticket.finish()
        }

        override fun onUnregistrationFailed(
            info: NsdServiceInfo,
            errorCode: Int,
        ) {
            if (ticket.markCleanupFailure()) {
                cleanupSignal.failed()
                owner.get()?.fail(DirectDiscoveryFailure.Cleanup)
            }
        }
    }
}
