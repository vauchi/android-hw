// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNsdManager
import java.io.IOException

@Implements(NsdManager::class)
class DirectNsdManager : ShadowNsdManager() {
    companion object {
        var registered: NsdServiceInfo? = null
        var registration: NsdManager.RegistrationListener? = null
        var registrations = 0
        var unregistrations = 0
        var unregisterFails = false
        var unregisterAbsent = false
        var onRegister: (() -> Unit)? = null
        var onUnregister: (() -> Unit)? = null
        var inNativeCall = false
        var discovery: NsdManager.DiscoveryListener? = null
        var discoveredType: String? = null
        var discoveries = 0
        var discoveryStops = 0
        var discoveryStopFails = false
        var discoveryStopAbsent = false
        var onDiscover: (() -> Unit)? = null
        var onDiscoveryStop: (() -> Unit)? = null
        var resolvedInfo: NsdServiceInfo? = null
        var resolution: NsdManager.ResolveListener? = null
        var resolutions = 0
        var resolutionStops = 0
        var onResolve: (() -> Unit)? = null
        var onResolutionStop: (() -> Unit)? = null

        fun resetNative() {
            registered = null
            registration = null
            registrations = 0
            unregistrations = 0
            unregisterFails = false
            unregisterAbsent = false
            onRegister = null
            onUnregister = null
            inNativeCall = false
            discovery = null
            discoveredType = null
            discoveries = 0
            discoveryStops = 0
            discoveryStopFails = false
            discoveryStopAbsent = false
            onDiscover = null
            onDiscoveryStop = null
            resolvedInfo = null
            resolution = null
            resolutions = 0
            resolutionStops = 0
            onResolve = null
            onResolutionStop = null
        }
    }

    @Implementation
    public override fun registerService(
        info: NsdServiceInfo,
        protocol: Int,
        listener: NsdManager.RegistrationListener,
    ) {
        check(protocol == NsdManager.PROTOCOL_DNS_SD)
        registered = info
        registration = listener
        registrations++
        inNativeCall = true
        try {
            onRegister?.invoke()
        } finally {
            inNativeCall = false
        }
    }

    @Implementation
    public override fun unregisterService(listener: NsdManager.RegistrationListener) {
        unregistrations++
        inNativeCall = true
        try {
            if (unregisterAbsent) throw IllegalArgumentException("listener absent")
            if (unregisterFails) throw IOException("private native state")
            onUnregister?.invoke()
        } finally {
            inNativeCall = false
        }
    }

    @Implementation
    public override fun discoverServices(
        type: String,
        protocol: Int,
        listener: NsdManager.DiscoveryListener,
    ) {
        check(protocol == NsdManager.PROTOCOL_DNS_SD)
        discoveredType = type
        discovery = listener
        discoveries++
        nativeCall { onDiscover?.invoke() }
    }

    @Implementation
    public override fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) {
        discoveryStops++
        nativeCall {
            if (discoveryStopAbsent) throw IllegalArgumentException("listener absent")
            if (discoveryStopFails) throw IOException("private native state")
            onDiscoveryStop?.invoke()
        }
    }

    @Implementation
    public override fun resolveService(
        info: NsdServiceInfo,
        listener: NsdManager.ResolveListener,
    ) {
        resolvedInfo = info
        resolution = listener
        resolutions++
        nativeCall { onResolve?.invoke() }
    }

    @Implementation(minSdk = 34)
    fun stopServiceResolution(listener: NsdManager.ResolveListener) {
        resolutionStops++
        nativeCall { onResolutionStop?.invoke() }
    }

    private fun nativeCall(action: () -> Unit) {
        val previous = inNativeCall
        inNativeCall = true
        try {
            action()
        } finally {
            inNativeCall = previous
        }
    }
}
