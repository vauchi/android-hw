// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import java.util.concurrent.atomic.AtomicBoolean

fun interface LocationPermissionHost {
    fun request(onResult: (Boolean) -> Unit): AutoCloseable
}

class AndroidLocationPort(
    context: Context,
    private val permissions: LocationPermissionHost,
    private val onFailure: (Event) -> Unit,
) {
    private val application = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    fun request(
        command: Command.LocationRequest,
        emit: (Event) -> Unit,
    ): AutoCloseable = Capture(emit).also { capture -> main.post { capture.start(command.timeoutMs) } }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(application, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasPermission(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private inner class Capture(
        private var emit: ((Event) -> Unit)?,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)
        private var permissionLease: AutoCloseable? = null
        private var manager: LocationManager? = null
        private var listener: LocationListener? = null
        private val deadline = Runnable { finish(Event.HardwareUnavailable("location")) }

        fun start(timeoutMs: UInt) {
            if (closed.get()) return
            if (timeoutMs == 0u) {
                finish(Event.HardwareUnavailable("location"))
                return
            }
            main.postDelayed(deadline, timeoutMs.toLong())
            try {
                if (hasPermission()) {
                    openProvider()
                } else {
                    var answered = false
                    val lease =
                        permissions.request { allowed ->
                            main.post {
                                if (!closed.get() && !answered) {
                                    answered = true
                                    if (!allowed || !hasPermission()) {
                                        finish(Event.PermissionDenied("location"))
                                    } else {
                                        try {
                                            emit?.invoke(Event.PermissionGranted("location"))
                                            openProvider()
                                        } catch (_: SecurityException) {
                                            finish(Event.PermissionDenied("location"))
                                        } catch (_: Exception) {
                                            finish(Event.HardwareError(error = "location_start_failed", transport = "location"))
                                        }
                                    }
                                }
                            }
                        }
                    if (closed.get()) releasePermission(lease) else permissionLease = lease
                }
            } catch (_: SecurityException) {
                finish(Event.PermissionDenied("location"))
            } catch (_: Exception) {
                finish(Event.HardwareError(error = "location_start_failed", transport = "location"))
            }
        }

        @SuppressLint("MissingPermission") // Checked again at acquisition and before returning any fix.
        private fun openProvider() {
            if (closed.get()) return
            if (!hasPermission()) {
                finish(Event.PermissionDenied("location"))
                return
            }
            val service = application.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            val provider = service?.let { pickProvider(it) }
            if (service == null || provider == null) {
                finish(Event.HardwareUnavailable("location"))
                return
            }
            manager = service
            val updates =
                object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (closed.get()) return
                        if (!hasPermission()) {
                            finish(Event.PermissionDenied("location"))
                            return
                        }
                        val accuracy = if (location.hasAccuracy()) location.accuracy else null
                        val valid =
                            location.latitude.isFinite() && location.latitude in -90.0..90.0 &&
                                location.longitude.isFinite() && location.longitude in -180.0..180.0 &&
                                (accuracy == null || accuracy.isFinite() && accuracy >= 0)
                        finish(
                            if (valid) {
                                Event.LocationResult(
                                    accuracyMeters = accuracy,
                                    latitude = location.latitude,
                                    longitude = location.longitude,
                                )
                            } else {
                                Event.HardwareUnavailable("location")
                            },
                        )
                    }

                    override fun onProviderDisabled(disabled: String) {
                        if (disabled == provider) finish(Event.HardwareUnavailable("location"))
                    }

                    override fun onProviderEnabled(provider: String) {}

                    @Deprecated("Required by the API 26 LocationListener contract")
                    override fun onStatusChanged(
                        provider: String?,
                        status: Int,
                        extras: Bundle?,
                    ) {}
                }
            listener = updates
            service.requestLocationUpdates(provider, 0L, 0f, updates, Looper.getMainLooper())
        }

        private fun pickProvider(service: LocationManager): String? =
            when {
                granted(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) && service.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER

                service.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER

                service.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER

                else -> null
            }

        private fun finish(event: Event) {
            if (!closed.compareAndSet(false, true)) return
            val callback = emit
            emit = null
            try {
                cleanup()
            } finally {
                callback?.invoke(event)
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            main.post {
                emit = null
                cleanup()
            }
        }

        private fun cleanup() {
            main.removeCallbacks(deadline)
            val service = manager
            val updates = listener
            manager = null
            listener = null
            try {
                if (updates != null) service?.removeUpdates(updates)
            } catch (_: Exception) {
                onFailure(Event.HardwareError(error = "location_cleanup_failed", transport = "location"))
            } finally {
                val lease = permissionLease
                permissionLease = null
                if (lease != null) releasePermission(lease)
            }
        }

        private fun releasePermission(lease: AutoCloseable) {
            try {
                lease.close()
            } catch (_: Exception) {
                onFailure(Event.HardwareError(error = "location_cleanup_failed", transport = "location"))
            }
        }
    }
}
