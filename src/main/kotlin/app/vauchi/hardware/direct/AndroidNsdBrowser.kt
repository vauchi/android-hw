// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ext.SdkExtensions
import androidx.core.content.ContextCompat
import app.vauchi.hardware.ble.NativeCallbackAdmission
import app.vauchi.hardware.ble.NativeCallbackFailure
import app.vauchi.hardware.ble.NativeCallbackQueue
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

internal class AndroidNsdBrowser(
    context: Context,
    request: NativeDirectRequest,
    private val slots: DirectNsdSlots = DirectNsdSlots.process,
    private val limits: DirectDiscoveryLimits = DirectDiscoveryLimits(),
    private val cleanupSignal: DirectCleanupSignal,
    private val callbacks: DirectDiscoveryCallbacks,
    executor: Executor,
) : DirectDiscoverySession {
    private val application = context.applicationContext
    private val serviceType =
        request.serviceType
            .lowercase(Locale.ROOT)
            .removeSuffix(".")
            .removeSuffix(".local") + "."
    private val guard = Any()
    private val main = Handler(Looper.getMainLooper())
    private val multicast = AndroidNsdMulticast(application, slots, cleanupSignal)
    private var manager: NsdManager? = null
    private var reservation: DirectNsdSlot.Ticket? = null
    private var listener: NsdManager.DiscoveryListener? = null
    private var resolving: Resolution? = null
    private var nativeCalled = false
    private var started = false
    private var closed = false
    private var cleanupFailed = false
    private var cleanupNotified = false
    private var ordinaryNotified = false
    private var pendingFailure: DirectDiscoveryFailure? = null
    private val queue =
        NativeCallbackQueue(
            Executor { drain ->
                // One main-thread handoff prevents inline executors from entering the host under native locks.
                if (!main.post {
                        try {
                            executor.execute(drain)
                        } catch (_: Exception) {
                            fail(DirectDiscoveryFailure.Io)
                        }
                    }
                ) {
                    throw RejectedExecutionException("direct_discovery_executor_unavailable")
                }
            },
            limits.callbackEvents,
            limits.callbackBytes,
        ) { reason ->
            fail(if (reason == NativeCallbackFailure.Capacity) DirectDiscoveryFailure.Capacity else DirectDiscoveryFailure.Io)
        }

    private class Resolution(
        val ticket: DirectNsdSlot.Ticket,
        val listener: NsdManager.ResolveListener,
    )

    override fun start(): Boolean {
        try {
            return synchronized(guard) {
                if (closed || started) return@synchronized false
                started = true
                try {
                    if (ContextCompat.checkSelfPermission(application, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) {
                        throw SecurityException("direct_discovery_denied")
                    }
                    val service =
                        application.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: throw DirectDiscoveryUnavailableException()
                    if (closed) return@synchronized false
                    manager = service
                    val ticket = slots.discovery.acquire() ?: return@synchronized false
                    reservation = ticket
                    if (!multicast.start()) {
                        release()
                        return@synchronized false
                    }
                    val callback = DirectNativeDiscovery(WeakReference(this), ticket, cleanupSignal)
                    listener = callback
                    nativeCalled = true
                    service.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, callback)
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

    internal fun found(
        ticket: DirectNsdSlot.Ticket,
        info: NsdServiceInfo,
    ) {
        try {
            synchronized(guard) {
                if (closed || reservation !== ticket || !ticket.isCurrent() || resolving != null) return
                try {
                    if (!DirectNsdMetadata.accepts(info, serviceType, limits.metadataBytes)) return
                    val service = manager ?: return
                    val resolveTicket = slots.resolution.acquire() ?: return
                    val callback = DirectNativeResolution(WeakReference(this), resolveTicket, cleanupSignal)
                    resolving = Resolution(resolveTicket, callback)
                    service.resolveService(info, callback)
                } catch (error: DirectNsdMetadataException) {
                    fail(error.reason)
                } catch (_: DirectDiscoveryCleanupException) {
                    fail(DirectDiscoveryFailure.Cleanup)
                } catch (_: SecurityException) {
                    fail(DirectDiscoveryFailure.Denied)
                } catch (_: Exception) {
                    fail(DirectDiscoveryFailure.Io)
                }
            }
        } finally {
            flushFailure()
        }
    }

    internal fun resolved(
        ticket: DirectNsdSlot.Ticket,
        info: NsdServiceInfo?,
    ) {
        try {
            synchronized(guard) {
                if (resolving?.ticket !== ticket) return
                resolving = null
                if (closed || info == null) return
                try {
                    val endpoint = DirectNsdMetadata.endpoint(info, serviceType, limits.metadataBytes)
                    when (queue.offer(64) { publish(endpoint) }) {
                        NativeCallbackAdmission.Overflow -> fail(DirectDiscoveryFailure.Capacity)
                        NativeCallbackAdmission.ExecutorUnavailable -> fail(DirectDiscoveryFailure.Io)
                        else -> Unit
                    }
                } catch (error: DirectNsdMetadataException) {
                    fail(error.reason)
                } catch (_: SecurityException) {
                    fail(DirectDiscoveryFailure.Denied)
                } catch (_: Exception) {
                    fail(DirectDiscoveryFailure.Io)
                }
            }
        } finally {
            flushFailure()
        }
    }

    private fun publish(endpoint: DirectNsdEndpoint) {
        if (synchronized(guard) { !closed }) callbacks.resolved(endpoint)
    }

    internal fun fail(reason: DirectDiscoveryFailure) {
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

    private fun recordCleanup() {
        cleanupFailed = true
        cleanupSignal.failed()
        if (!cleanupNotified) pendingFailure = DirectDiscoveryFailure.Cleanup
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
        if (reason != null) callbacks.failure(reason)
    }

    private fun release() {
        if (closed) return
        closed = true
        queue.close()
        val ticket = reservation
        val callback = listener
        val pending = resolving
        val service = manager
        if (!nativeCalled) {
            ticket?.finish()
        } else if (ticket?.isCurrent() == true && callback != null && service != null) {
            try {
                service.stopServiceDiscovery(callback)
            } catch (_: IllegalArgumentException) {
                // Android defines this as an already absent listener.
                ticket.finish()
            } catch (_: Exception) {
                ticket.markCleanupFailure()
                recordCleanup()
            }
        }
        if (pending?.ticket?.isCurrent() == true && service != null &&
            (
                Build.VERSION.SDK_INT >= 34 || Build.VERSION.SDK_INT >= 33 &&
                    SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7
            )
        ) {
            try {
                service.stopServiceResolution(pending.listener)
            } catch (_: IllegalArgumentException) {
                pending.ticket.finish()
            } catch (_: Exception) {
                pending.ticket.markCleanupFailure()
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
        resolving = null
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
}
