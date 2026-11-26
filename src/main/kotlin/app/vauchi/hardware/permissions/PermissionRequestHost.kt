// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.permissions

/** Native permission launch and callback ownership; calls run on the Android main owner. */
fun interface PermissionRequestHost {
    fun request(
        permissions: List<String>,
        onFinished: () -> Unit,
        onUnavailable: () -> Unit,
    ): AutoCloseable
}
