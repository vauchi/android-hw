// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import app.vauchi.contract.NetworkCost
import app.vauchi.hardware.AndroidHardwareExecutor
import app.vauchi.hardware.camera.CameraPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import java.util.concurrent.Executor

// Feature: contact_recovery.feature @device-link
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidHardwareLocalAddressTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val manager = application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val events = mutableListOf<Event>()
    private val owners = mutableListOf<AndroidHardwareExecutor>()
    private var admit: (Event) -> Boolean = { events.add(it) }

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @After
    fun release() {
        owners.forEach(AndroidHardwareExecutor::close)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun owner(context: Context = application) =
        AndroidHardwareExecutor(context, CameraPort { _, _ -> AutoCloseable {} }, Executor(Runnable::run)) { admit(it) }
            .also(owners::add)

    @Test
    fun addressAndCostShareOwnerAdmissionAndRetireTogether() {
        val executor = owner()
        assertEquals(true, executor.startLocalAddressObservation())
        assertEquals(true, executor.startLocalAddressObservation())
        assertEquals(true, executor.startNetworkCostObservation())
        assertEquals(2, native.networkCallbacks.size)
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null), Event.NetworkCostChanged(NetworkCost.Unknown)), events)
        executor.close()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        assertEquals(false, executor.startLocalAddressObservation())
    }

    @Test
    fun nativeAddressChangesUseTheProductionOwnerAndCloseFencesCallbacks() {
        val executor = owner()
        executor.startLocalAddressObservation()
        val callback = native.networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(7)
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.2.3/24"))
        executor.close()
        callback.onLost(wifi)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null), Event.LocalNetworkAddressChanged("192.168.2.3")), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun refusedAdmissionClosesObservationAndOtherNativeAcquisition() {
        val executor = owner()
        admit = { false }
        assertEquals(false, executor.startLocalAddressObservation())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, executor.execute(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
        assertEquals(emptyList<Event>(), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun reentrantClosureFromInitialObservationRetiresTheRegisteredCallback() {
        val executor = owner()
        admit = { event ->
            events.add(event)
            executor.close()
            true
        }
        assertEquals(false, executor.startLocalAddressObservation())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null)), events)
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun throwingAdmissionAfterARealAddressClosesBothNetworkObservers() {
        val executor = owner()
        executor.startLocalAddressObservation()
        val callback = native.networkCallbacks.single()
        executor.startNetworkCostObservation()
        admit = { throw IllegalStateException("secret native path") }
        val wifi = ShadowNetwork.newInstance(8)
        callback.onAvailable(wifi)
        callback.onLinkPropertiesChanged(wifi, localAddressLinks("10.2.3.4/8"))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Event.LocalNetworkAddressChanged(null), Event.NetworkCostChanged(NetworkCost.Unknown)), events)
        assertEquals(false, executor.startLocalAddressObservation())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun missingServiceReportsSafeUnknownAndLeavesUnrelatedCommandsAvailable() {
        val unavailable =
            object : ContextWrapper(application) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? =
                    if (name ==
                        Context.CONNECTIVITY_SERVICE
                    ) {
                        null
                    } else {
                        super.getSystemService(name)
                    }
            }
        val executor = owner(unavailable)
        assertEquals(false, executor.startLocalAddressObservation())
        assertEquals(
            listOf(Event.HardwareError("local_address_start_failed", "local_address"), Event.LocalNetworkAddressChanged(null)),
            events,
        )
        assertEquals(true, executor.execute(Command.ScheduleWakeup(0u, 0u, 0u, 0u, 0u)))
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }
}
