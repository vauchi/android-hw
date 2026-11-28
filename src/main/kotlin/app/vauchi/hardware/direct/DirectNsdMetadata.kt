// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale

internal class DirectNsdMetadataException(
    val reason: DirectDiscoveryFailure,
) : IllegalArgumentException(
        if (reason == DirectDiscoveryFailure.Capacity) "direct_discovery_capacity" else "direct_discovery_invalid",
    )

internal object DirectNsdMetadata {
    @Suppress("DEPRECATION") // API 26–33 expose the single-host representation.
    fun accepts(
        info: NsdServiceInfo,
        expectedType: String,
        maximumBytes: Int,
        api: DirectNsdApi = DirectNsdApi.current(),
        fields: DirectNsdFields = AndroidDirectNsdFields,
    ): Boolean {
        require(maximumBytes in 1..65536) { "invalid discovery metadata budget" }
        var bytes = 0L

        fun charge(size: Int) {
            bytes += size.toLong()
            if (bytes > maximumBytes) capacity()
        }
        charge(field(info.serviceName, 63))
        charge(field(info.serviceType, 253))
        if (nativeType(info.serviceType) != nativeType(expectedType)) return false
        if (info.port !in 0..65535) invalid()
        val attributes = info.attributes
        if (attributes.size > 32) capacity()
        var count = 0
        for ((key, value) in attributes) {
            if (++count > 32) capacity()
            charge(field(key, 63))
            charge(value?.size ?: 0)
        }
        if (api.addresses) {
            val addresses = fields.addresses(info)
            if (addresses.size > 16) capacity()
            count = 0
            for (address in addresses) {
                if (++count > 16) capacity()
                charge(addressBytes(address))
            }
        } else {
            info.host?.let { charge(addressBytes(it)) }
        }
        if (api.subtypes) {
            val subtypes = fields.subtypes(info)
            if (subtypes.size > 32) capacity()
            count = 0
            for (subtype in subtypes) {
                if (++count > 32) capacity()
                charge(field(subtype, 63))
            }
        }
        if (api.hostname) fields.hostname(info)?.let { charge(field(it, 253)) }
        return true
    }

    @Suppress("DEPRECATION") // Preserve the observed native address, including its IPv6 scope.
    fun endpoint(
        info: NsdServiceInfo,
        expectedType: String,
        maximumBytes: Int,
        api: DirectNsdApi = DirectNsdApi.current(),
        fields: DirectNsdFields = AndroidDirectNsdFields,
    ): DirectNsdEndpoint {
        if (!accepts(info, expectedType, maximumBytes, api, fields)) invalid()
        val port = info.port
        if (port !in 1..65535) invalid()
        val host = if (api.addresses) fields.addresses(info).firstOrNull() else info.host
        if (host == null) invalid()
        return DirectNsdEndpoint(InetSocketAddress(host, port), if (Build.VERSION.SDK_INT >= 33) info.network else null)
    }

    private fun nativeType(value: String): String = value.lowercase(Locale.ROOT).removeSuffix(".").removeSuffix(".local") + "."

    private fun field(
        value: String?,
        maximum: Int,
    ): Int {
        if (value.isNullOrEmpty()) invalid()
        if (value.length > maximum) capacity()
        if (value.any(Char::isISOControl)) invalid()
        val bytes = value.toByteArray(Charsets.UTF_8).size
        if (bytes > maximum) capacity()
        return bytes
    }

    private fun addressBytes(address: InetAddress): Int = address.address.size.also { if (it != 4 && it != 16) invalid() }

    private fun invalid(): Nothing = throw DirectNsdMetadataException(DirectDiscoveryFailure.Io)

    private fun capacity(): Nothing = throw DirectNsdMetadataException(DirectDiscoveryFailure.Capacity)
}
