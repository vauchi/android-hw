// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

internal fun interface LocalAddressPlatform {
    fun observe(onAddress: (String?) -> Unit): AutoCloseable
}

internal class LocalAddressCleanupFailed : RuntimeException()
