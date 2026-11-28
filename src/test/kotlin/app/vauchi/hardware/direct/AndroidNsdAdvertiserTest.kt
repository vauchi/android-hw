// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.WifiManager
import android.os.Build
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — owned native DNS-SD registration.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [DirectNsdManager::class, DirectNsdMulticastLock::class])
class AndroidNsdAdvertiserTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val request =
        NativeDirectRequest.from(
            Command.DirectSend(
                DirectEndpoint(17u, "127.0.0.1", 29u, 0u, "_vauchi-exchange._tcp.local."),
                false,
                listOf(3u),
            ),
        )
    private val slots = DirectNsdSlots()
    private val failures = mutableListOf<DirectDiscoveryFailure>()
    private val cleanup = AtomicBoolean()
    private val wifi get() = application.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val callback get() = requireNotNull(DirectNsdManager.registration)
    private val info get() = requireNotNull(DirectNsdManager.registered)

    @Before fun setup() {
        DirectNsdManager.resetNative()
        DirectNsdMulticastLock.releaseFails = false
        DirectNsdMulticastLock.releaseDoesNothing = false
        DirectNsdMulticastLock.last = null
        shadowOf(application).grantPermissions(Manifest.permission.INTERNET, Manifest.permission.CHANGE_WIFI_MULTICAST_STATE)
    }

    private fun advertiser(
        port: Int = 43210,
        context: Context = application,
    ) = AndroidNsdAdvertiser(
        context,
        request,
        port,
        slots,
        DirectCleanupSignal { cleanup.set(true) },
    ) { failure ->
        assertFalse("host failure must leave the native call", DirectNsdManager.inNativeCall)
        failures.add(failure)
    }

    @Test fun startsOnlyOnceWithTheActualPortAndAnOpaqueRegistrationName() {
        val advertiser = advertiser()
        assertEquals(0, DirectNsdManager.registrations)
        assertTrue(advertiser.start())
        assertFalse(advertiser.start())
        assertEquals(43210, info.port)
        assertEquals("_vauchi-exchange._tcp.", info.serviceType)
        assertEquals(info.serviceName, UUID.fromString(info.serviceName).toString())
        assertEquals(1, DirectNsdManager.registrations)
        advertiser.close()
        advertiser.close()
        assertEquals(1, DirectNsdManager.unregistrations)
        callback.onServiceUnregistered(info)
        assertNotNull(slots.registration.acquire())
    }

    @Test fun olderAndroidOwnsAMulticastLockUntilClose() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        assertEquals(if (Build.VERSION.SDK_INT < 33) 1 else 0, shadowOf(wifi).activeLockCount)
        advertiser.close()
        assertEquals(0, shadowOf(wifi).activeLockCount)
    }

    @Test fun pendingUnregisterBlocksReplacementUntilItsNativeAcknowledgment() {
        val first = advertiser()
        assertTrue(first.start())
        val firstCallback = callback
        val firstInfo = info
        first.close()
        advertiser().use { assertFalse(it.start()) }
        assertEquals(1, DirectNsdManager.registrations)
        firstCallback.onServiceUnregistered(firstInfo)
        advertiser().use {
            assertTrue(it.start())
            assertNotEquals(firstInfo.serviceName, info.serviceName)
            firstCallback.onServiceUnregistered(firstInfo)
            assertNull(slots.registration.acquire())
        }
    }

    @Test fun synchronousRegistrationFailureReleasesTheReservationWithoutUnregistering() {
        DirectNsdManager.onRegister = { callback.onRegistrationFailed(info, 0) }
        advertiser().use {
            assertFalse(it.start())
            assertEquals(listOf(DirectDiscoveryFailure.Io), failures)
            assertEquals(0, DirectNsdManager.unregistrations)
            assertEquals(0, shadowOf(wifi).activeLockCount)
            assertNotNull(slots.registration.acquire())
        }
    }

    @Test fun failedUnregisterReleasesLocalResourcesAndPreservesTheCleanupFault() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        DirectNsdManager.unregisterFails = true
        assertEquals(
            "direct_discovery_cleanup_failed",
            assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser.close() }.message,
        )
        assertTrue(cleanup.get())
        assertEquals(0, shadowOf(wifi).activeLockCount)
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser.close() }
        assertEquals(1, DirectNsdManager.unregistrations)
        assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser().start() }
    }

    @Test fun lateUnregisterFailureCannotBecomeSuccessfulCleanup() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        advertiser.close()
        callback.onUnregistrationFailed(info, 0)
        callback.onUnregistrationFailed(info, 0)
        assertTrue(cleanup.get())
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser.close() }
        assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser().start() }
    }

    @Test fun staleFailureAfterTerminalAckCannotPoisonANewerReservation() {
        val first = advertiser()
        assertTrue(first.start())
        val oldCallback = callback
        val oldInfo = info
        first.close()
        oldCallback.onServiceUnregistered(oldInfo)
        advertiser().use {
            assertTrue(it.start())
            oldCallback.onUnregistrationFailed(oldInfo, 0)
            assertFalse(cleanup.get())
            assertEquals(emptyList<DirectDiscoveryFailure>(), failures)
        }
    }

    @Test fun closingBeforeStartPreventsNativeAcquisition() {
        val advertiser = advertiser()
        advertiser.close()
        assertFalse(advertiser.start())
        assertEquals(0, DirectNsdManager.registrations)
        assertEquals(0, shadowOf(wifi).activeLockCount)
    }

    @Test fun normalPermissionDenialDoesNotLeaveAReservationOrLock() {
        shadowOf(application).denyPermissions(Manifest.permission.INTERNET)
        advertiser().use {
            assertFalse(it.start())
            assertEquals(listOf(DirectDiscoveryFailure.Denied), failures)
            assertEquals(0, DirectNsdManager.registrations)
            assertEquals(0, shadowOf(wifi).activeLockCount)
            assertNotNull(slots.registration.acquire())
        }
    }

    @Test fun usesTheApplicationContextAndRejectsAnUnboundPort() {
        val wrapper =
            object : ContextWrapper(application) {
                override fun getSystemService(name: String): Any = error("activity context retained")
            }
        advertiser(context = wrapper).use { assertTrue(it.start()) }
        assertThrows(IllegalArgumentException::class.java) { advertiser(port = 0) }
        assertThrows(IllegalArgumentException::class.java) { advertiser(port = 65536) }
    }

    @Test fun anAlreadyAbsentListenerReleasesItsReservationWithoutAFault() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        DirectNsdManager.unregisterAbsent = true
        advertiser.close()
        assertFalse(cleanup.get())
        assertEquals(emptyList<DirectDiscoveryFailure>(), failures)
        assertNotNull(slots.registration.acquire())
        assertEquals(0, shadowOf(wifi).activeLockCount)
    }

    @Test fun synchronousStopFailureIsDeliveredAfterLeavingTheNativeCall() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        DirectNsdManager.onUnregister = { callback.onUnregistrationFailed(info, 0) }
        assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser.close() }
        assertEquals(listOf(DirectDiscoveryFailure.Cleanup), failures)
        assertTrue(cleanup.get())
        assertEquals(1, DirectNsdManager.unregistrations)
    }

    @Test fun cancellationDuringManagerLookupCannotStartALateRegistration() {
        lateinit var advertiser: AndroidNsdAdvertiser
        val wrapper =
            object : ContextWrapper(application) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? {
                    if (name == Context.NSD_SERVICE) advertiser.close()
                    return application.getSystemService(name)
                }
            }
        advertiser = advertiser(context = wrapper)
        assertFalse(advertiser.start())
        assertEquals(0, DirectNsdManager.registrations)
        assertEquals(0, shadowOf(wifi).activeLockCount)
        assertNotNull(slots.registration.acquire())
    }

    @Test
    @Config(sdk = [26])
    fun failedMulticastReleaseRemainsFencedAfterTheRegistrationAcknowledgment() {
        val first = advertiser()
        assertTrue(first.start())
        DirectNsdMulticastLock.releaseFails = true
        try {
            assertThrows(DirectDiscoveryCleanupException::class.java) { first.close() }
            assertTrue(cleanup.get())
            callback.onServiceUnregistered(info)
            assertEquals(1, shadowOf(wifi).activeLockCount)
            assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser().start() }
            assertEquals(1, DirectNsdManager.registrations)
            assertEquals(1, shadowOf(wifi).activeLockCount)
        } finally {
            DirectNsdMulticastLock.releaseFails = false
            DirectNsdMulticastLock.last?.takeIf { it.isHeld }?.release()
        }
    }

    @Test
    @Config(sdk = [26])
    fun multicastCapacityRefusesBeforeRegistrationAndReleasesTheOtherReservation() {
        val retained = requireNotNull(slots.multicast.acquire())
        advertiser().use { assertFalse(it.start()) }
        assertEquals(0, DirectNsdManager.registrations)
        assertEquals(0, shadowOf(wifi).activeLockCount)
        assertNotNull(slots.registration.acquire())
        assertTrue(retained.isCurrent())
    }

    @Test
    @Config(sdk = [26])
    fun aNativeReleaseThatLeavesTheLockHeldCannotFreeItsBudget() {
        val advertiser = advertiser()
        assertTrue(advertiser.start())
        DirectNsdMulticastLock.releaseDoesNothing = true
        try {
            assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser.close() }
            callback.onServiceUnregistered(info)
            assertTrue(cleanup.get())
            assertEquals(1, shadowOf(wifi).activeLockCount)
            assertThrows(DirectDiscoveryCleanupException::class.java) { advertiser().start() }
            assertEquals(1, DirectNsdManager.registrations)
        } finally {
            DirectNsdMulticastLock.releaseDoesNothing = false
            DirectNsdMulticastLock.last?.takeIf { it.isHeld }?.release()
        }
    }
}
