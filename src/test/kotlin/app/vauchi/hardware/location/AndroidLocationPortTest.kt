// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.location

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidLocationPortTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val locations = shadowOf(manager)
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()
    private var permissionResult: ((Boolean) -> Unit)? = null
    private var permissionRequests = 0
    private var permissionCloses = 0
    private val port =
        AndroidLocationPort(
            context,
            LocationPermissionHost { callback ->
                permissionRequests++
                permissionResult = callback
                AutoCloseable { permissionCloses++ }
            },
            events::add,
        )

    @Before
    fun prepareProvidersWithoutPermission() {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        locations.setLocationEnabled(true)
        locations.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        locations.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
        assertEquals(true, manager.isProviderEnabled(LocationManager.GPS_PROVIDER))
        assertEquals(true, manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
    }

    private fun start(timeout: UInt = 1000u): AutoCloseable =
        port.request(Command.LocationRequest(timeout), events::add).also { main.idle() }

    private fun fix(
        provider: String = LocationManager.GPS_PROVIDER,
        accuracy: Float? = 4f,
    ) = Location(provider).apply {
        latitude = 42.25
        longitude = -71.5
        time = 1000
        elapsedRealtimeNanos = 1_000_000_000
        accuracy?.let { this.accuracy = it }
    }

    @Test
    fun permissionDenialFinishesAndClosesThePermissionRequest() {
        val lease = start()
        assertEquals(1, permissionRequests)
        permissionResult!!.invoke(false)
        main.idle()
        main.idleFor(Duration.ofSeconds(2))
        lease.close()
        main.idle()

        assertEquals(listOf(Event.PermissionDenied("location")), events)
        assertEquals(1, permissionCloses)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun theDeadlineIncludesTimeSpentWaitingForPermission() {
        val lease = start()
        assertEquals(1, permissionRequests)
        main.idleFor(Duration.ofMillis(1000))
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionResult!!.invoke(true)
        main.idle()
        lease.close()
        main.idle()

        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
        assertEquals(1, permissionCloses)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun closingBeforePermissionArrivesSuppressesEveryLateResult() {
        val lease = start()
        assertEquals(1, permissionRequests)
        lease.close()
        main.idle()
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        permissionResult!!.invoke(true)
        main.idleFor(Duration.ofSeconds(2))

        assertEquals(emptyList<Event>(), events)
        assertEquals(1, permissionCloses)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun aFineFixEmitsExactCoordinatesOnceAndReleasesTheListener() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val lease = start()
        assertEquals(1, locations.getLocationUpdateListeners(LocationManager.GPS_PROVIDER).size)
        assertEquals(0, locations.getLocationUpdateListeners(LocationManager.NETWORK_PROVIDER).size)
        locations.simulateLocation(fix())
        main.idle()
        locations.simulateLocation(fix(accuracy = 8f))
        main.idleFor(Duration.ofSeconds(2))
        lease.close()
        main.idle()

        assertEquals(listOf(Event.LocationResult(accuracyMeters = 4f, latitude = 42.25, longitude = -71.5)), events)
        assertEquals(0, permissionRequests)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun coarsePermissionUsesNetworkAndPreservesMissingAccuracy() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val lease = start()
        assertEquals(emptyList<Event>(), events)
        assertEquals(1, locations.getLocationUpdateListeners(LocationManager.NETWORK_PROVIDER).size)
        locations.simulateLocation(fix(LocationManager.NETWORK_PROVIDER, accuracy = null))
        main.idle()
        lease.close()
        main.idle()

        assertEquals(listOf(Event.LocationResult(accuracyMeters = null, latitude = 42.25, longitude = -71.5)), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun timingOutOrClosingReleasesTheActiveProvider() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        start()
        assertEquals(1, locations.locationUpdateListeners.size)
        main.idleFor(Duration.ofMillis(1000))
        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)

        events.clear()
        val lease = start()
        assertEquals(1, locations.locationUpdateListeners.size)
        lease.close()
        lease.close()
        main.idle()
        locations.simulateLocation(fix())
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(emptyList<Event>(), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun unavailableProvidersAndRevokedPermissionDoNotProduceAFix() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        locations.setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        locations.setProviderEnabled(LocationManager.NETWORK_PROVIDER, false)
        start()
        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)

        events.clear()
        locations.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        start()
        assertEquals(1, locations.locationUpdateListeners.size)
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        locations.simulateLocation(fix())
        main.idle()
        assertEquals(listOf(Event.PermissionDenied("location")), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun aGrantedRequestStillVerifiesTheActualPermissionBeforeCapture() {
        start()
        assertEquals(1, permissionRequests)
        permissionResult!!.invoke(true)
        main.idle()
        assertEquals(listOf(Event.PermissionDenied("location")), events)
        assertEquals(1, permissionCloses)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }
}
