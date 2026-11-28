// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.nsd.NsdServiceInfo
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.channels.SocketChannel

// Feature: contact_exchange.feature @exchange — bound native discovery metadata without losing scope.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
@Suppress("DEPRECATION") // Legacy host setters exercise the supported Android 26 representation.
class DirectNsdMetadataTest {
    private val type = "_vauchi-exchange._tcp."

    private fun info() =
        NsdServiceInfo().apply {
            serviceName = "peer"
            serviceType = type
        }

    @Test fun acceptsMatchingNativeTypeSpellingsAndLeavesTheNativeRecordIntact() {
        for (native in listOf(type, "_VAUCHI-EXCHANGE._TCP", "_vauchi-exchange._tcp.local.")) {
            val info = info().apply { serviceType = native }
            assertTrue(DirectNsdMetadata.accepts(info, type, 4096))
            assertEquals(native, info.serviceType)
            assertEquals("peer", info.serviceName)
        }
    }

    @Test fun anotherServiceTypeDoesNotBecomeAnEndpoint() {
        val other = info().apply { serviceType = "_other._tcp." }
        assertFalse(DirectNsdMetadata.accepts(other, type, 4096))
        assertEquals(
            DirectDiscoveryFailure.Io,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.endpoint(other, type, 4096)
            }.reason,
        )
    }

    @Test fun endpointSnapshotPreservesTheObservedIpv6ScopeAndPort() {
        val bytes =
            ByteArray(16).apply {
                this[0] = 0xfe.toByte()
                this[1] = 0x80.toByte()
                this[15] = 1
            }
        val host = Inet6Address.getByAddress(null, bytes, 7)
        val info =
            info().apply {
                setHost(host)
                port = 43210
            }
        val endpoint = DirectNsdMetadata.endpoint(info, type, 4096)
        info.port = 123
        assertSame(host, endpoint.address)
        assertEquals(7, (endpoint.address as Inet6Address).scopeId)
        assertEquals(43210, endpoint.port)
    }

    @Test fun incompleteResolutionCannotPublishAMissingHostOrUnboundPort() {
        val info = info()
        assertEquals(
            DirectDiscoveryFailure.Io,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.endpoint(info, type, 4096)
            }.reason,
        )
        info.host = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        assertEquals(
            DirectDiscoveryFailure.Io,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.endpoint(info, type, 4096)
            }.reason,
        )
    }

    @Test fun invalidNamesAndUtf8ByteOverflowHaveFixedRefusals() {
        for (name in listOf("", "a\u0000b")) {
            val bad = info().apply { serviceName = name }
            assertEquals(
                DirectDiscoveryFailure.Io,
                assertThrows(DirectNsdMetadataException::class.java) {
                    DirectNsdMetadata.accepts(bad, type, 4096)
                }.reason,
            )
        }
        for (name in listOf("x".repeat(64), "é".repeat(32))) {
            val bad = info().apply { serviceName = name }
            assertEquals(
                "direct_discovery_capacity",
                assertThrows(DirectNsdMetadataException::class.java) {
                    DirectNsdMetadata.accepts(bad, type, 4096)
                }.message,
            )
        }
    }

    @Test fun nativeTxtValuesCountTowardTheMetadataBudget() {
        val info = info().apply { setAttribute("extra", "x".repeat(200)) }
        assertTrue(DirectNsdMetadata.accepts(info, type, 4096))
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(info, type, 128)
            }.reason,
        )
    }

    @Test fun tooManyNativeAttributesAreRefusedEvenWhenTheirBytesFit() {
        val info = info()
        repeat(33) { info.setAttribute("k$it", "x") }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(info, type, 4096)
            }.reason,
        )
    }

    @Test fun oversizedFieldsAreRefusedBeforeInspectingTheirCharacters() {
        val oversized = info().apply { serviceName = "x".repeat(100000) + "\u0000" }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(oversized, type, 4096)
            }.reason,
        )
    }

    private class ExtendedFields : DirectNsdFields {
        var addresses: List<InetAddress> = emptyList()
        var subtypes: Set<String> = emptySet()
        var hostname: String? = null
        var unavailable = false

        override fun addresses(info: NsdServiceInfo): List<InetAddress> {
            check(!unavailable)
            return addresses
        }

        override fun subtypes(info: NsdServiceInfo): Set<String> {
            check(!unavailable)
            return subtypes
        }

        override fun hostname(info: NsdServiceInfo): String? {
            check(!unavailable)
            return hostname
        }
    }

    @Test
    @Config(sdk = [35])
    fun extensionProvidedAddressesCannotBypassTheirBudgetOnApi33() {
        val fields = ExtendedFields().apply { addresses = List(17) { InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) } }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(info(), type, 4096, DirectNsdApi(33, 7), fields)
            }.reason,
        )
    }

    @Test
    @Config(sdk = [35])
    fun extensionProvidedSubtypesCannotBypassTheirBudgetOnApi33() {
        val fields = ExtendedFields().apply { subtypes = (0 until 33).map { "_type$it" }.toSet() }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(info(), type, 4096, DirectNsdApi(33, 12), fields)
            }.reason,
        )
    }

    @Test
    @Config(sdk = [35])
    fun extensionProvidedHostnameCannotBypassItsBudgetOnApi35() {
        val fields = ExtendedFields().apply { hostname = "x".repeat(254) }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(info(), type, 4096, DirectNsdApi(35, 17), fields)
            }.reason,
        )
    }

    @Test
    @Config(sdk = [35])
    fun unavailableExtensionFieldsAreNeverRequested() {
        val fields = ExtendedFields().apply { unavailable = true }
        assertTrue(DirectNsdMetadata.accepts(info(), type, 4096, DirectNsdApi(33, 6), fields))
    }

    @Test
    @Config(sdk = [35])
    fun endpointRetainsTheNativeNetworkForSubsequentSocketBinding() {
        val network = ShadowNetwork.newInstance(42)
        val info =
            info().apply {
                setNetwork(network)
                setHost(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                port = 43210
            }
        val endpoint = DirectNsdMetadata.endpoint(info, type, 4096)
        assertSame(network, endpoint.network)
        assertEquals(43210, endpoint.port)
    }

    @Test
    @Config(sdk = [35])
    fun endpointBindsTheObservedNetworkToTheUnconnectedNativeSocket() {
        val network = ShadowNetwork.newInstance(42)
        val info =
            info().apply {
                setNetwork(network)
                setHost(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                port = 43210
            }
        val endpoint = DirectNsdMetadata.endpoint(info, type, 4096)
        SocketChannel.open().use { socket ->
            assertFalse(shadowOf(network).isSocketBound(socket.socket()))
            endpoint.bind(socket)
            assertTrue(shadowOf(network).isSocketBound(socket.socket()))
            assertFalse(socket.isConnected)
        }
    }

    @Test
    @Config(sdk = [35])
    fun nativeAddressAndSubtypeCollectionsAreBounded() {
        val addresses =
            info().apply {
                setHostAddresses(List(17) { InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) })
            }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(addresses, type, 4096)
            }.reason,
        )
        val subtypes = info().apply { setSubtypes((0 until 33).map { "_type$it" }.toSet()) }
        assertEquals(
            DirectDiscoveryFailure.Capacity,
            assertThrows(DirectNsdMetadataException::class.java) {
                DirectNsdMetadata.accepts(subtypes, type, 4096)
            }.reason,
        )
    }
}
