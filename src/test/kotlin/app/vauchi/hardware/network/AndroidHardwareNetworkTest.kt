// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.util.concurrent.Executor

// Feature: sync_updates.feature @sync
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareNetworkTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val manager = application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val wifi = ShadowNetwork.newInstance(1)
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private var accept = true
    private var accepted: () -> Unit = {}

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun owner(context: Context = application): AndroidHardwareExecutor =
        AndroidHardwareExecutor(context, CameraPort { _, _ -> AutoCloseable {} }, Executor(Runnable::run)) {
            if (accept) {
                events.add(it)
                accepted()
                true
            } else {
                false
            }
        }.also(owners::add)

    private fun capabilities(unmetered: Boolean) =
        ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            if (unmetered) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

    @Suppress("DEPRECATION") // Robolectric's native network fixture uses NetworkInfo (#773).
    private fun connect(unmetered: Boolean) {
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, 1, 0, true, true)
        native.addNetwork(wifi, info)
        native.setActiveNetworkInfo(info)
        native.setNetworkCapabilities(wifi, capabilities(unmetered))
    }

    @Test
    fun startupIsIdempotentAndPublishesTheNativeSnapshotThroughOwnerAdmission() {
        connect(unmetered = false)
        val executor = owner()
        assertTrue(executor.startNetworkCostObservation())
        assertTrue(executor.startNetworkCostObservation())
        assertEquals(1, native.networkCallbacks.size)
        assertEquals(listOf(Event.NetworkCostChanged(NetworkCost.Metered)), events)
    }

    @Test
    fun changesReachTheSameOwnerAndCloseFencesAlreadyIssuedCallbacks() {
        connect(unmetered = false)
        val executor = owner()
        assertTrue(executor.startNetworkCostObservation())
        val callback = native.networkCallbacks.single()
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = true))
        executor.close()
        callback.onLost(wifi)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(listOf(Event.NetworkCostChanged(NetworkCost.Metered), Event.NetworkCostChanged(NetworkCost.Unmetered)), events)
    }

    @Test
    fun closingFromTheSnapshotCallbackFencesImmediatelyAndReleasesOnTheOwner() {
        val executor = owner()
        accepted = executor::close
        assertFalse(executor.startNetworkCostObservation())
        assertFalse(executor.execute(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(listOf(Event.NetworkCostChanged(NetworkCost.Unknown)), events)
    }

    @Test
    fun refusedAdmissionTerminatesNativeObservationAndOtherAcquisition() {
        val executor = owner()
        accept = false
        assertFalse(executor.startNetworkCostObservation())
        assertFalse(executor.execute(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun aClosedOwnerNeverAcquiresANativeWatch() {
        val executor = owner()
        executor.close()
        assertFalse(executor.startNetworkCostObservation())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun missingNativeServiceDoesNotPreventUnrelatedPreparedCommands() {
        val missing =
            object : ContextWrapper(application) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? =
                    if (name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)
            }
        val executor = owner(missing)
        assertFalse(executor.startNetworkCostObservation())
        assertEquals(
            listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), Event.NetworkCostChanged(NetworkCost.Unknown)),
            events,
        )
        assertTrue(executor.execute(Command.SaveRestorableState("opaque")))
        assertEquals("opaque", executor.readRestorableState())
    }

    @Test
    fun workerClosureFencesImmediatelyAndReleasesTheNativeWatchOnItsOwner() {
        val executor = owner()
        assertTrue(executor.startNetworkCostObservation())
        val callback = native.networkCallbacks.single()
        val worker = Thread(executor::close)
        worker.start()
        worker.join(2_000)
        assertFalse(worker.isAlive)
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, capabilities(unmetered = true))
        assertEquals(listOf(Event.NetworkCostChanged(NetworkCost.Unknown)), events)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    @Config(shadows = [RegistrationFailingConnectivity::class])
    fun partialNativeRegistrationIsRolledBackThroughTheProductionOwner() {
        val executor = owner()
        assertFalse(executor.startNetworkCostObservation())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        val failed = native as RegistrationFailingConnectivity
        failed.installed.onAvailable(wifi)
        assertEquals(
            listOf(Event.HardwareError("network_cost_start_failed", "network_cost"), Event.NetworkCostChanged(NetworkCost.Unknown)),
            events,
        )
    }
}
