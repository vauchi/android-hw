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
class AndroidLocationFailureTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val locations = shadowOf(context.getSystemService(Context.LOCATION_SERVICE) as LocationManager)
    private val main = shadowOf(Looper.getMainLooper())
    private val events = mutableListOf<Event>()

    @Before
    fun enableProvidersWithoutPermission() {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        locations.setLocationEnabled(true)
        locations.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        locations.setProviderEnabled(LocationManager.NETWORK_PROVIDER, true)
    }

    private fun fix() =
        Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 42.25
            longitude = -71.5
            time = 1000
            elapsedRealtimeNanos = 1_000_000_000
            accuracy = 4f
        }

    @Test
    fun grantingPermissionStartsCaptureOnceAndThenReleasesBothLeases() {
        var answer: ((Boolean) -> Unit)? = null
        var closes = 0
        val port =
            AndroidLocationPort(
                context,
                LocationPermissionHost { callback ->
                    answer = callback
                    AutoCloseable { closes++ }
                },
                events::add,
            )
        val lease = port.request(Command.LocationRequest(1000u), events::add)
        main.idle()
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        answer!!.invoke(true)
        answer!!.invoke(true)
        main.idle()
        assertEquals(1, locations.locationUpdateListeners.size)
        locations.simulateLocation(fix().apply { provider = LocationManager.NETWORK_PROVIDER })
        main.idle()
        lease.close()
        main.idleFor(Duration.ofSeconds(2))

        assertEquals(listOf(Event.PermissionGranted("location"), Event.LocationResult(4f, 42.25, -71.5)), events)
        assertEquals(1, closes)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun anExpiredOrAlreadyCancelledRequestDoesNotOpenThePermissionDialog() {
        var requests = 0
        val port =
            AndroidLocationPort(
                context,
                LocationPermissionHost {
                    requests++
                    AutoCloseable {}
                },
                events::add,
            )
        port.request(Command.LocationRequest(0u), events::add)
        main.idle()
        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
        assertEquals(0, requests)

        events.clear()
        port.request(Command.LocationRequest(1000u), events::add).close()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(emptyList<Event>(), events)
        assertEquals(0, requests)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }

    @Test
    fun disablingTheSelectedProviderTerminatesCaptureImmediately() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val port = AndroidLocationPort(context, LocationPermissionHost { error("already granted") }, events::add)
        val lease = port.request(Command.LocationRequest(1000u), events::add)
        main.idle()
        assertEquals(1, locations.locationUpdateListeners.size)
        locations.setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        main.idle()
        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
        lease.close()
        main.idleFor(Duration.ofSeconds(2))
        assertEquals(listOf(Event.HardwareUnavailable("location")), events)
    }

    @Test
    fun malformedNativeFixesNeverReachTheContractAsCoordinates() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val port = AndroidLocationPort(context, LocationPermissionHost { error("already granted") }, events::add)
        for (invalid in listOf(
            fix().apply { latitude = Double.NaN },
            fix().apply { latitude = 91.0 },
            fix().apply { latitude = -91.0 },
            fix().apply { longitude = Double.POSITIVE_INFINITY },
            fix().apply { longitude = 181.0 },
            fix().apply { longitude = -181.0 },
            fix().apply { accuracy = Float.NaN },
            fix().apply { accuracy = Float.POSITIVE_INFINITY },
            fix().apply { accuracy = -1f },
        )) {
            events.clear()
            val lease = port.request(Command.LocationRequest(1000u), events::add)
            main.idle()
            locations.simulateLocation(invalid)
            main.idle()
            lease.close()
            main.idle()
            assertEquals(listOf(Event.HardwareUnavailable("location")), events)
            assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
        }
    }

    @Test
    fun aFailingPermissionHostProducesASanitizedTerminalError() {
        val port =
            AndroidLocationPort(
                context,
                LocationPermissionHost {
                    throw IllegalStateException("sensitive-native-description")
                },
                events::add,
            )
        port.request(Command.LocationRequest(1000u), events::add)
        main.idleFor(Duration.ofSeconds(2))

        assertEquals(listOf(Event.HardwareError(error = "location_start_failed", transport = "location")), events)
        assertEquals(emptyList<Any>(), locations.locationUpdateListeners)
    }
}
