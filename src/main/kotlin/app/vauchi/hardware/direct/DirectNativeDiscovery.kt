// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.lang.ref.WeakReference

internal class DirectNativeDiscovery(
    private val owner: WeakReference<AndroidNsdBrowser>,
    private val ticket: DirectNsdSlot.Ticket,
    private val cleanup: DirectCleanupSignal,
) : NsdManager.DiscoveryListener {
    override fun onDiscoveryStarted(type: String) = Unit

    override fun onServiceFound(info: NsdServiceInfo) {
        owner.get()?.found(ticket, info)
    }

    override fun onServiceLost(info: NsdServiceInfo) = Unit

    override fun onStartDiscoveryFailed(
        type: String,
        errorCode: Int,
    ) {
        if (ticket.finish()) owner.get()?.fail(DirectDiscoveryFailure.Io)
    }

    override fun onDiscoveryStopped(type: String) {
        if (ticket.finish()) owner.get()?.fail(DirectDiscoveryFailure.Io)
    }

    override fun onStopDiscoveryFailed(
        type: String,
        errorCode: Int,
    ) {
        if (ticket.markCleanupFailure()) {
            cleanup.failed()
            owner.get()?.fail(DirectDiscoveryFailure.Cleanup)
        }
    }
}

internal class DirectNativeResolution(
    private val owner: WeakReference<AndroidNsdBrowser>,
    private val ticket: DirectNsdSlot.Ticket,
    private val cleanup: DirectCleanupSignal,
) : NsdManager.ResolveListener {
    override fun onServiceResolved(info: NsdServiceInfo) {
        if (ticket.finish()) owner.get()?.resolved(ticket, info)
    }

    override fun onResolveFailed(
        info: NsdServiceInfo,
        errorCode: Int,
    ) {
        if (ticket.finish()) owner.get()?.resolved(ticket, null)
    }

    override fun onResolutionStopped(info: NsdServiceInfo) {
        if (ticket.finish()) owner.get()?.resolved(ticket, null)
    }

    override fun onStopResolutionFailed(
        info: NsdServiceInfo,
        errorCode: Int,
    ) {
        if (errorCode == NsdManager.FAILURE_OPERATION_NOT_RUNNING) {
            if (ticket.finish()) owner.get()?.resolved(ticket, null)
        } else if (ticket.markCleanupFailure()) {
            cleanup.failed()
            owner.get()?.fail(DirectDiscoveryFailure.Cleanup)
        }
    }
}
