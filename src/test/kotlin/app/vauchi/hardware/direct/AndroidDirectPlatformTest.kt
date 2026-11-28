// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.DirectEndpoint
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

// Feature: contact_exchange.feature @exchange — Android direct tools bind native ownership.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [DirectNsdManager::class, DirectNsdMulticastLock::class])
class AndroidDirectPlatformTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val worker = DirectWorker()
    private val slots = DirectNsdSlots()
    private val failures = mutableListOf<DirectFailure>()
    private val cleanup = AtomicBoolean()
    private val sessions = mutableListOf<DirectSession>()
    private val callbacks =
        object : DirectCallbacks {
            override fun received(bytes: ByteArray) {
                fail("no peer was provided")
            }

            override fun failed(reason: DirectFailure) {
                failures.add(reason)
            }
        }
    private val request =
        NativeDirectRequest.from(
            Command.DirectSend(
                DirectEndpoint(17u, "127.0.0.1", 1000u, 0u, "_prepared._tcp.local."),
                true,
                listOf(7u),
            ),
        )

    @Before fun setup() {
        DirectNsdManager.resetNative()
        DirectNsdMulticastLock.releaseFails = false
        DirectNsdMulticastLock.releaseDoesNothing = false
        DirectNsdMulticastLock.last = null
        shadowOf(application).grantPermissions(Manifest.permission.INTERNET, Manifest.permission.CHANGE_WIFI_MULTICAST_STATE)
    }

    private fun platform(context: Context = application) = AndroidDirectPlatform(context, Executor(Runnable::run), worker, slots)

    private fun open(platform: AndroidDirectPlatform = platform()) =
        requireNotNull(platform.open(request, callbacks, DirectCleanupSignal { cleanup.set(true) })).also(sessions::add)

    @After fun close() {
        sessions.forEach { runCatching { it.close() } }
        worker.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun closingTheUnstartedPlatformLeaseCannotStartNativeDiscovery() {
        val session = open()
        assertEquals(0, DirectNsdManager.discoveries)
        session.close()
        assertFalse(session.start())
        assertEquals(0, DirectNsdManager.discoveries)
    }

    @Test fun usesTheApplicationContextAndTheSuppliedNsdType() {
        val wrapper =
            object : ContextWrapper(application) {
                override fun getSystemService(name: String): Any = error("activity context retained")
            }
        val session = open(platform(wrapper))
        assertTrue(session.start())
        assertEquals("_prepared._tcp.", DirectNsdManager.discoveredType)
        session.close()
        assertEquals(1, DirectNsdManager.discoveryStops)
        assertTrue(failures.isEmpty())
        assertFalse(cleanup.get())
    }

    @Test fun fallbackResolutionRetainsTheSuppliedAddressAndPortWithoutNativeNetwork() {
        val tools = AndroidDirectTools(application, Executor(Runnable::run), worker, slots)
        val endpoint = tools.resolve("127.0.0.1", 43210)
        assertEquals("127.0.0.1", endpoint.address.hostAddress)
        assertEquals(43210, endpoint.port)
        assertNull(endpoint.network)
    }

    @Test fun deniedInternetPermissionFailsBeforeAllocatingNativeConnectionOwnership() {
        shadowOf(application).denyPermissions(Manifest.permission.INTERNET)
        val tools = AndroidDirectTools(application, Executor(Runnable::run), worker, slots)
        assertEquals("direct_permission_denied", assertThrows(SecurityException::class.java) { tools.connection() }.message)
    }
}
