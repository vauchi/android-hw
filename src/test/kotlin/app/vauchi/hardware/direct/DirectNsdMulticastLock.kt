// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.wifi.WifiManager
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowWifiManager

@Implements(WifiManager.MulticastLock::class)
class DirectNsdMulticastLock : ShadowWifiManager.ShadowMulticastLock() {
    @RealObject private lateinit var lock: WifiManager.MulticastLock

    companion object {
        var releaseFails = false
        var releaseDoesNothing = false
        var last: WifiManager.MulticastLock? = null
    }

    @Implementation
    public override fun acquire() {
        super.acquire()
        last = lock
    }

    @Implementation
    public override fun release() {
        if (releaseFails) error("private native multicast state")
        if (releaseDoesNothing) return
        super.release()
    }
}
