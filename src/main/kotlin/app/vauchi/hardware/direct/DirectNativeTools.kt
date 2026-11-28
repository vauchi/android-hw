// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.lang.ref.WeakReference

internal interface DirectNativeTools {
    fun nanoTime(): Long

    fun connection(): DirectTcpConnection

    fun submit(owner: WeakReference<DirectWorkerTask>): AutoCloseable?

    fun schedule(
        delayMillis: Long,
        action: () -> Unit,
    ): AutoCloseable

    fun resolve(
        host: String,
        port: Int,
    ): DirectNsdEndpoint

    fun browse(
        request: NativeDirectRequest,
        cleanup: DirectCleanupSignal,
        callbacks: DirectDiscoveryCallbacks,
    ): DirectDiscoverySession

    fun advertise(
        request: NativeDirectRequest,
        port: Int,
        cleanup: DirectCleanupSignal,
        onFailure: (DirectDiscoveryFailure) -> Unit,
    ): DirectDiscoverySession
}
