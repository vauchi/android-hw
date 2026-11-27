// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Event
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// Feature: contact_recovery.feature @device-link
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class LocalAddressOwnerLifetimeTest {
    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val manager = application.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val native = shadowOf(manager)
    private val events = mutableListOf<Event>()
    private val owner =
        AndroidHardwareExecutor(
            application,
            CameraPort {
                _,
                _,
                ->
                AutoCloseable {}
            },
            Executor(Runnable::run),
        ) { events.add(it) }

    @Before
    fun resetNativeNetworks() = native.clearAllNetworks()

    @After
    fun release() {
        owner.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun destructionRetiresAddressAndCostObservationThroughTheSameOwner() {
        val host = Host()
        host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        assertEquals(true, owner.bindToLifecycle(host.lifecycle))
        owner.startLocalAddressObservation()
        owner.startNetworkCostObservation()
        val before = events.toList()
        val callbacks = native.networkCallbacks.toList()
        host.lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        val wifi = ShadowNetwork.newInstance(8)
        callbacks.forEach { callback ->
            callback.onAvailable(wifi)
            callback.onLinkPropertiesChanged(wifi, localAddressLinks("192.168.5.6/24"))
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(before, events)
        assertEquals(false, owner.startLocalAddressObservation())
        assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
    }

    @Test
    fun workerCloseFencesCallbacksBeforeMainThreadResourceRetirement() {
        owner.startLocalAddressObservation()
        val callback = native.networkCallbacks.single()
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit { owner.close() }.get(5, TimeUnit.SECONDS)
            val wifi = ShadowNetwork.newInstance(9)
            callback.onAvailable(wifi)
            callback.onLinkPropertiesChanged(wifi, localAddressLinks("10.6.7.8/8"))
            assertEquals(listOf(Event.LocalNetworkAddressChanged(null)), events)
            assertEquals(false, owner.startLocalAddressObservation())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(emptySet<ConnectivityManager.NetworkCallback>(), native.networkCallbacks)
        } finally {
            worker.shutdownNow()
        }
    }
}
