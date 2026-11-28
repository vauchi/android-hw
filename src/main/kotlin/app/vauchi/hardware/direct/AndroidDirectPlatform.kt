// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import app.vauchi.hardware.ble.AndroidBleGattScheduler
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.Executor

internal class AndroidDirectPlatform(
    context: Context,
    eventsExecutor: Executor,
    worker: DirectWorker = DirectWorker.process,
    slots: DirectNsdSlots = DirectNsdSlots.process,
    private val faults: DirectProcessFault = DirectProcessFault.process,
) : DirectPlatform {
    private val tools = AndroidDirectTools(context.applicationContext, eventsExecutor, worker, slots, faults)

    override fun open(
        request: NativeDirectRequest,
        callbacks: DirectCallbacks,
        cleanup: DirectCleanupSignal,
    ): DirectSession {
        val state = faults
        if (state.isFailed) throw DirectSessionCleanupException()
        val signal =
            DirectCleanupSignal {
                state.failed()
                cleanup.failed()
            }
        return NativeDirectSession(request, tools, callbacks, signal)
    }
}

internal class AndroidDirectTools(
    context: Context,
    private val eventsExecutor: Executor,
    private val worker: DirectWorker,
    private val slots: DirectNsdSlots,
    private val faults: DirectProcessFault = DirectProcessFault.process,
) : DirectNativeTools {
    private val application = context.applicationContext
    private val timers = AndroidBleGattScheduler()
    private val limits = DirectDiscoveryLimits()

    private fun requireHealthy() {
        if (faults.isFailed) throw DirectSessionCleanupException()
        if (ContextCompat.checkSelfPermission(application, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("direct_permission_denied")
        }
    }

    override fun nanoTime(): Long {
        requireHealthy()
        return System.nanoTime()
    }

    override fun connection(): DirectTcpConnection {
        requireHealthy()
        return DirectTcpConnection()
    }

    override fun submit(owner: WeakReference<DirectWorkerTask>): AutoCloseable? {
        requireHealthy()
        return worker.submit(owner)
    }

    override fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable = timers.schedule(delayMillis, action)

    override fun resolve(
        host: String,
        port: Int,
    ): DirectNsdEndpoint {
        requireHealthy()
        val address = InetSocketAddress(host, port)
        if (address.isUnresolved) throw UnknownHostException("direct_address_unavailable")
        return DirectNsdEndpoint(address, null)
    }

    override fun browse(
        request: NativeDirectRequest,
        cleanup: DirectCleanupSignal,
        callbacks: DirectDiscoveryCallbacks,
    ): DirectDiscoverySession {
        requireHealthy()
        return AndroidNsdBrowser(application, request, slots, limits, cleanup, callbacks, eventsExecutor)
    }

    override fun advertise(
        request: NativeDirectRequest,
        port: Int,
        cleanup: DirectCleanupSignal,
        onFailure: (DirectDiscoveryFailure) -> Unit,
    ): DirectDiscoverySession {
        requireHealthy()
        return AndroidNsdAdvertiser(application, request, port, slots, cleanup, onFailure)
    }
}
