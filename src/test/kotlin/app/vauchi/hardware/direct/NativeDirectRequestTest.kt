// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import app.vauchi.contract.DirectFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

// Feature: contact_exchange.feature @exchange — own Core's direct-link execution inputs.
class NativeDirectRequestTest {
    private val endpoint = DirectEndpoint(17u, "127.0.0.1", 29u, 19283u, "_vauchi-exchange._tcp.local.")
    private val command = Command.DirectSend(endpoint, true, listOf(3u, 4u))

    @Test fun preservesTheSuppliedEndpointAndRoleWithoutLegacyDefaults() {
        val request = NativeDirectRequest.from(command)
        assertEquals(endpoint.serviceType, request.serviceType)
        assertEquals(endpoint.fallbackHost, request.fallbackHost)
        assertEquals(19283, request.port)
        assertEquals(17L, request.browseTimeoutMillis)
        assertEquals(29L, request.ioTimeoutMillis)
        assertEquals(true, request.isInitiator)
        assertFalse(NativeDirectRequest.from(command.copy(isInitiator = false)).isInitiator)
    }

    @Test fun ownsThePayloadAndEveryReturnedNativeBuffer() {
        val bytes = mutableListOf<UByte>(3u, 4u)
        val request = NativeDirectRequest.from(command.copy(payload = bytes))
        bytes.fill(99u)
        val first = request.payload()
        first.fill(88)
        assertArrayEquals(byteArrayOf(3, 4), request.payload())
    }

    @Test fun fullUnsignedTimeoutAndPortRepresentationsDoNotNarrowOrClamp() {
        for (port in listOf<UShort>(0u, 65535u)) {
            val request =
                NativeDirectRequest.from(
                    command.copy(
                        endpoint =
                            endpoint.copy(
                                browseTimeoutMs = UInt.MAX_VALUE,
                                ioTimeoutMs = UInt.MAX_VALUE,
                                port = port,
                            ),
                    ),
                )
            assertEquals(port.toInt(), request.port)
            assertEquals(4294967295L, request.browseTimeoutMillis)
            assertEquals(4294967295L, request.ioTimeoutMillis)
        }
        val zero = NativeDirectRequest.from(command.copy(endpoint = endpoint.copy(browseTimeoutMs = 0u, ioTimeoutMs = 0u)))
        assertEquals(0L, zero.browseTimeoutMillis)
        assertEquals(0L, zero.ioTimeoutMillis)
    }

    @Test fun payloadBoundsComeFromTheSharedFrameAndRejectBeforeNativeWork() {
        val full = List(DirectFrame.MAX_PAYLOAD) { 7.toUByte() }
        assertEquals(DirectFrame.MAX_PAYLOAD, NativeDirectRequest.from(command.copy(payload = full)).payload().size)
        for (payload in listOf(emptyList(), List(DirectFrame.MAX_PAYLOAD + 1) { 0.toUByte() })) {
            assertEquals(
                "direct_payload_invalid",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeDirectRequest.from(command.copy(payload = payload))
                }.message,
            )
        }
    }

    @Test fun inconsistentCollectionSizeCannotOverrunOrSilentlyTruncateTheSnapshot() {
        val inconsistent =
            object : AbstractList<UByte>() {
                override val size = 1

                override fun get(index: Int): UByte = 1u

                override fun iterator(): Iterator<UByte> = listOf<UByte>(1u, 2u).iterator()
            }
        assertEquals(
            "direct_payload_invalid",
            assertThrows(IllegalArgumentException::class.java) {
                NativeDirectRequest.from(command.copy(payload = inconsistent))
            }.message,
        )
    }

    @Test fun structurallyInvalidEndpointTextHasFixedRefusals() {
        for (host in listOf("", "a\nb", "host name", "x".repeat(254))) {
            assertEquals(
                "direct_endpoint_invalid",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeDirectRequest.from(command.copy(endpoint = endpoint.copy(fallbackHost = host)))
                }.message,
            )
        }
        for (service in listOf("", "_service._udp.local.", "\u0000_tcp", "_" + "x".repeat(64) + "._tcp.")) {
            assertEquals(
                "direct_endpoint_invalid",
                assertThrows(IllegalArgumentException::class.java) {
                    NativeDirectRequest.from(command.copy(endpoint = endpoint.copy(serviceType = service)))
                }.message,
            )
        }
    }

    @Test fun diagnosticsContainNoEndpointOrPayload() {
        val request = NativeDirectRequest.from(command)
        assertEquals("NativeDirectRequest", request.toString())
    }

    @Test fun nativeDnsServiceSpellingsArePreservedWithOrWithoutATrailingDot() {
        for (service in listOf("_http._tcp", "_http._tcp.", "_http._tcp.local", "_http._tcp.local.")) {
            val request = NativeDirectRequest.from(command.copy(endpoint = endpoint.copy(serviceType = service)))
            assertEquals(service, request.serviceType)
        }
    }
}
