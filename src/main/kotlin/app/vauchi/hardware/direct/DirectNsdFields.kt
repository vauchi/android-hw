// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import java.net.InetAddress

internal data class DirectNsdApi(
    val sdk: Int,
    val tExtension: Int,
) {
    val addresses get() = sdk >= 34 || sdk >= 33 && tExtension >= 7
    val subtypes get() = sdk >= 35 || sdk >= 33 && tExtension >= 12
    val hostname get() = sdk >= 36 || sdk >= 33 && tExtension >= 17

    companion object {
        fun current(): DirectNsdApi =
            DirectNsdApi(
                Build.VERSION.SDK_INT,
                if (Build.VERSION.SDK_INT >= 33) SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) else 0,
            )
    }
}

internal interface DirectNsdFields {
    fun addresses(info: NsdServiceInfo): List<InetAddress>

    fun subtypes(info: NsdServiceInfo): Set<String>

    fun hostname(info: NsdServiceInfo): String?
}

internal object AndroidDirectNsdFields : DirectNsdFields {
    override fun addresses(info: NsdServiceInfo): List<InetAddress> {
        if (Build.VERSION.SDK_INT >= 34 || Build.VERSION.SDK_INT >= 33 &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7
        ) {
            return info.hostAddresses
        }
        error("direct_discovery_api_unavailable")
    }

    override fun subtypes(info: NsdServiceInfo): Set<String> {
        if (Build.VERSION.SDK_INT >= 35 || Build.VERSION.SDK_INT >= 33 &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 12
        ) {
            return info.subtypes
        }
        error("direct_discovery_api_unavailable")
    }

    override fun hostname(info: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= 36 || Build.VERSION.SDK_INT >= 33 &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 17
        ) {
            return info.hostname
        }
        error("direct_discovery_api_unavailable")
    }
}
