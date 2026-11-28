// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.app.Application
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — bounded, cancellable native DNS-SD discovery.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [DirectNsdManager::class, DirectNsdMulticastLock::class])
class AndroidNsdBrowserTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val request =
        NativeDirectRequest.from(
            Command.DirectSend(DirectEndpoint(17u, "127.0.0.1", 29u, 1u, "_vauchi-exchange._tcp.local."), true, listOf(3u)),
        )
    private val slots = DirectNsdSlots()
    private val results = mutableListOf<DirectNsdEndpoint>()
    private val failures = mutableListOf<DirectDiscoveryFailure>()
    private val cleanup = AtomicBoolean()
    private val tasks = ArrayDeque<Runnable>()
    private val discovery get() = requireNotNull(DirectNsdManager.discovery)
    private val resolution get() = requireNotNull(DirectNsdManager.resolution)

    @Before fun setup() {
        DirectNsdManager.resetNative()
        DirectNsdMulticastLock.releaseFails = false
        DirectNsdMulticastLock.releaseDoesNothing = false
        DirectNsdMulticastLock.last = null
        shadowOf(application).grantPermissions(Manifest.permission.INTERNET, Manifest.permission.CHANGE_WIFI_MULTICAST_STATE)
    }

    private fun browser(
        limits: DirectDiscoveryLimits = DirectDiscoveryLimits(),
        executor: Executor = Executor(tasks::addLast),
    ) = AndroidNsdBrowser(
        application,
        request,
        slots,
        limits,
        DirectCleanupSignal { cleanup.set(true) },
        object : DirectDiscoveryCallbacks {
            override fun resolved(endpoint: DirectNsdEndpoint) {
                assertFalse(DirectNsdManager.inNativeCall)
                results.add(endpoint)
            }

            override fun failure(reason: DirectDiscoveryFailure) {
                assertFalse(DirectNsdManager.inNativeCall)
                failures.add(reason)
            }
        },
        executor,
    )

    @Suppress("DEPRECATION")
    private fun peer(port: Int = 54321) =
        NsdServiceInfo().apply {
            serviceName = "opaque-peer"
            serviceType = "_vauchi-exchange._tcp."
            this.port = port
            host = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        }

    private fun drain() {
        shadowOf(Looper.getMainLooper()).idle()
        while (tasks.isNotEmpty()) tasks.removeFirst().run()
    }

    @Test fun ownsDiscoveryUntilTheNativeStopAcknowledgesIt() {
        val first = browser()
        assertEquals(0, DirectNsdManager.discoveries)
        assertTrue(first.start())
        assertFalse(first.start())
        assertEquals("_vauchi-exchange._tcp.", DirectNsdManager.discoveredType)
        val old = discovery
        first.close()
        first.close()
        browser().use { assertFalse(it.start()) }
        assertEquals(1, DirectNsdManager.discoveryStops)
        old.onDiscoveryStopped("_vauchi-exchange._tcp.")
        browser().use { assertTrue(it.start()) }
    }

    @Test fun resolvesTheOriginalNativeRecordThenQueuesAnOwnedEndpointSnapshot() {
        browser().use {
            assertTrue(it.start())
            val observed = peer()
            val network = if (Build.VERSION.SDK_INT >= 33) ShadowNetwork.newInstance(42).also { observed.network = it } else null
            discovery.onServiceFound(observed)
            assertSame(observed, DirectNsdManager.resolvedInfo)
            resolution.onServiceResolved(observed)
            observed.port = 65432
            assertTrue(results.isEmpty())
            drain()
            assertEquals(1, results.size)
            assertEquals(54321, results.single().port)
            assertSame(network, results.single().network)
        }
    }

    @Test fun unresolvedNativeWorkCannotBeOverbookedAcrossReplacementOrStaleCallbacks() {
        val first = browser()
        assertTrue(first.start())
        val oldDiscovery = discovery
        discovery.onServiceFound(peer())
        val oldResolution = resolution
        first.close()
        assertEquals(if (Build.VERSION.SDK_INT >= 34) 1 else 0, DirectNsdManager.resolutionStops)
        oldDiscovery.onDiscoveryStopped("_vauchi-exchange._tcp.")
        browser().use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            assertEquals(1, DirectNsdManager.resolutions)
            oldResolution.onServiceResolved(peer())
            discovery.onServiceFound(peer())
            assertEquals(2, DirectNsdManager.resolutions)
            oldResolution.onServiceResolved(peer())
            assertNull(slots.resolution.acquire())
            drain()
            assertTrue(results.isEmpty())
        }
    }

    @Test fun oversizedPeerMetadataFailsBeforeNativeResolution() {
        browser(DirectDiscoveryLimits(metadataBytes = 128)).use {
            assertTrue(it.start())
            discovery.onServiceFound(peer().apply { setAttribute("payload", "x".repeat(200)) })
            assertEquals(0, DirectNsdManager.resolutions)
            assertEquals(listOf(DirectDiscoveryFailure.Capacity), failures)
            assertEquals(1, DirectNsdManager.discoveryStops)
            assertNotNull(slots.resolution.acquire())
        }
    }

    @Test fun callbackByteBudgetDropsTheEndpointAndReportsCapacityOnce() {
        browser(DirectDiscoveryLimits(callbackBytes = 1)).use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            resolution.onServiceResolved(peer())
            drain()
            assertTrue(results.isEmpty())
            assertEquals(listOf(DirectDiscoveryFailure.Capacity), failures)
            assertEquals(1, DirectNsdManager.discoveryStops)
        }
    }

    @Test fun callbackCountBudgetDiscardsTheQueuedEndpointsOnOverflow() {
        browser(DirectDiscoveryLimits(callbackEvents = 1)).use {
            assertTrue(it.start())
            repeat(2) {
                discovery.onServiceFound(peer())
                resolution.onServiceResolved(peer())
            }
            drain()
            assertTrue(results.isEmpty())
            assertEquals(listOf(DirectDiscoveryFailure.Capacity), failures)
        }
    }

    @Test fun rejectedCallbackExecutorClosesNativeDiscovery() {
        browser(executor = Executor { throw RejectedExecutionException("private state") }).use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            resolution.onServiceResolved(peer())
            drain()
            assertTrue(results.isEmpty())
            assertEquals(listOf(DirectDiscoveryFailure.Io), failures)
            assertEquals(1, DirectNsdManager.discoveryStops)
        }
    }

    @Test fun synchronousStartFailureIsDeliveredOutsideTheNativeCall() {
        DirectNsdManager.onDiscover = { discovery.onStartDiscoveryFailed("_vauchi-exchange._tcp.", 0) }
        browser().use {
            assertFalse(it.start())
            assertEquals(listOf(DirectDiscoveryFailure.Io), failures)
            assertEquals(0, DirectNsdManager.discoveryStops)
            assertNotNull(slots.discovery.acquire())
        }
    }

    @Test fun lateStopFailurePoisonsReplacementAndRemainsVisibleAfterClose() {
        val browser = browser()
        assertTrue(browser.start())
        browser.close()
        discovery.onStopDiscoveryFailed("_vauchi-exchange._tcp.", 0)
        discovery.onStopDiscoveryFailed("_vauchi-exchange._tcp.", 0)
        assertTrue(cleanup.get())
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser.close() }
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser().start() }
    }

    @Test fun unsuccessfulPeerResolutionKeepsDiscoveryOpenForTheNextObservation() {
        browser().use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            resolution.onResolveFailed(peer(), 0)
            discovery.onServiceFound(peer())
            resolution.onServiceResolved(peer())
            drain()
            assertEquals(2, DirectNsdManager.resolutions)
            assertEquals(1, results.size)
            assertTrue(failures.isEmpty())
        }
    }

    @Test fun closeBeforeStartOrQueuedDeliveryPreventsHostResults() {
        val unstarted = browser()
        unstarted.close()
        assertFalse(unstarted.start())
        assertEquals(0, DirectNsdManager.discoveries)
        browser().use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            resolution.onServiceResolved(peer())
            it.close()
            drain()
            assertTrue(results.isEmpty())
        }
    }

    @Test fun permissionDenialLeavesNoNativeWorkOrReservations() {
        shadowOf(application).denyPermissions(Manifest.permission.INTERNET)
        browser().use {
            assertFalse(it.start())
            assertEquals(listOf(DirectDiscoveryFailure.Denied), failures)
            assertEquals(0, DirectNsdManager.discoveries)
            assertNotNull(slots.discovery.acquire())
        }
    }

    @Test fun synchronousResolutionCannotEnterTheHostWhileAndroidIsBeingCalled() {
        DirectNsdManager.onResolve = { resolution.onServiceResolved(requireNotNull(DirectNsdManager.resolvedInfo)) }
        browser(executor = Executor(Runnable::run)).use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            assertTrue(results.isEmpty())
            drain()
            assertEquals(1, results.size)
        }
    }

    @Test fun failedNativeDiscoveryStopIsPersistentAndReleasesTheMulticastLock() {
        val browser = browser()
        assertTrue(browser.start())
        DirectNsdManager.discoveryStopFails = true
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser.close() }
        assertTrue(cleanup.get())
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser.close() }
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser().start() }
        assertNotNull(slots.multicast.acquire())
    }

    @Test fun anAlreadyAbsentNativeDiscoveryIsSuccessfulCleanup() {
        browser().use {
            assertTrue(it.start())
            DirectNsdManager.discoveryStopAbsent = true
            it.close()
            assertNotNull(slots.discovery.acquire())
            assertTrue(failures.isEmpty())
            assertFalse(cleanup.get())
        }
    }

    @Test
    @Config(sdk = [35])
    fun resolutionStopAcknowledgmentReleasesTheReservationWithoutDeliveringAnEndpoint() {
        browser().use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            DirectNsdManager.onResolutionStop = { resolution.onResolutionStopped(peer()) }
            it.close()
            assertEquals(1, DirectNsdManager.resolutionStops)
            assertNotNull(slots.resolution.acquire())
            drain()
            assertTrue(results.isEmpty())
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    @Config(sdk = [35])
    fun aKnownAbsentResolutionIsSuccessfulCleanup() {
        browser().use {
            assertTrue(it.start())
            discovery.onServiceFound(peer())
            DirectNsdManager.onResolutionStop = { resolution.onStopResolutionFailed(peer(), 5) }
            it.close()
            assertNotNull(slots.resolution.acquire())
            assertFalse(cleanup.get())
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    @Config(sdk = [35])
    fun anUncertainResolutionStopPoisonsTheProcessSlotEvenAfterClose() {
        val browser = browser()
        assertTrue(browser.start())
        discovery.onServiceFound(peer())
        browser.close()
        resolution.onStopResolutionFailed(peer(), 0)
        assertTrue(cleanup.get())
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertThrows(DirectDiscoveryCleanupException::class.java) { browser.close() }
        assertThrows(DirectDiscoveryCleanupException::class.java) { slots.resolution.acquire() }
    }
}
