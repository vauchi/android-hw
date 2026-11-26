// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.nfc.cardemulation.HostApduService
import android.os.Bundle

class NfcHceService : HostApduService() {
    override fun processCommandApdu(
        commandApdu: ByteArray,
        extras: Bundle?,
    ): ByteArray? {
        if (!NfcHceRegistry.receive(this, commandApdu, ::sendResponseApdu)) notifyUnhandled()
        // Android calls this on main; Core supplies the prepared reply asynchronously.
        return null
    }

    override fun onDeactivated(reason: Int) {
        NfcHceRegistry.deactivate(this)
    }

    override fun onDestroy() {
        NfcHceRegistry.deactivate(this)
        super.onDestroy()
    }
}
