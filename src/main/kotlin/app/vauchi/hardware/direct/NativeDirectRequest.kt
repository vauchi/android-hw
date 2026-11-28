// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import app.vauchi.contract.Command
import app.vauchi.contract.DirectFrame

internal class NativeDirectRequest private constructor(
    val isInitiator: Boolean,
    val serviceType: String,
    val fallbackHost: String,
    val port: Int,
    val browseTimeoutMillis: Long,
    val ioTimeoutMillis: Long,
    private val bytes: ByteArray,
) {
    fun payload(): ByteArray = bytes.copyOf()

    override fun toString(): String = "NativeDirectRequest"

    companion object {
        private val servicePattern =
            Regex("_[A-Za-z0-9](?:[A-Za-z0-9-]{0,60}[A-Za-z0-9])?\\._tcp(?:\\.local)?\\.?", RegexOption.IGNORE_CASE)

        fun from(command: Command.DirectSend): NativeDirectRequest {
            val endpoint = command.endpoint
            val host = endpoint.fallbackHost
            require(
                host.length in 1..253 && host.none { it.isISOControl() || it.isWhitespace() } &&
                    host.toByteArray(Charsets.UTF_8).size <= 253,
            ) { "direct_endpoint_invalid" }
            require(endpoint.serviceType.length <= 253 && servicePattern.matches(endpoint.serviceType)) { "direct_endpoint_invalid" }
            val size = command.payload.size
            require(size in 1..DirectFrame.MAX_PAYLOAD) { "direct_payload_invalid" }
            val owned = ByteArray(size)
            var index = 0
            for (value in command.payload) {
                require(index < size) { "direct_payload_invalid" }
                owned[index++] = value.toByte()
            }
            require(index == size) { "direct_payload_invalid" }
            return NativeDirectRequest(
                command.isInitiator,
                endpoint.serviceType,
                host,
                endpoint.port.toInt(),
                endpoint.browseTimeoutMs.toLong(),
                endpoint.ioTimeoutMs.toLong(),
                owned,
            )
        }
    }
}
