// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.nfc.tech.IsoDep
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowIsoDep

@Implements(IsoDep::class)
class RawIsoDep : ShadowIsoDep() {
    companion object {
        val writes = mutableListOf<List<UByte>>()
        var beforeConnect: () -> Unit = {}
        var afterConnect: () -> Unit = {}
        var connects = 0
    }

    @Implementation
    override fun connect() {
        connects++
        beforeConnect()
        super.connect()
        afterConnect()
    }

    @Implementation
    override fun transceive(data: ByteArray): ByteArray {
        writes.add(data.map(Byte::toUByte))
        return super.transceive(data)
    }
}
