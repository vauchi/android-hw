// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class NfcHceServiceTest {
    private val received = mutableListOf<ByteArray>()
    private val failures = mutableListOf<NfcFailure>()
    private val channel = requireNotNull(NfcHceRegistry.open(received::add, failures::add))
    private val controller = Robolectric.buildService(NfcHceService::class.java).create()
    private val service = controller.get()

    @After
    fun releaseService() {
        channel.close()
        controller.destroy()
    }

    @Test
    fun osEntryPointDefersTheResponseAndForwardsEvenSelectApdusToCore() {
        val raw = byteArrayOf(0, 0xa4.toByte(), 4, 0, 1, 0x42)
        assertNull(service.processCommandApdu(raw, null))
        assertArrayEquals(raw, received.single())
        service.onDeactivated(0)
        assertEquals(listOf(NfcFailure.Io), failures)
    }

    @Test
    fun destroyingTheServiceReleasesAnUnansweredTap() {
        service.processCommandApdu(byteArrayOf(1), null)
        service.onDestroy()
        assertEquals(listOf(NfcFailure.Io), failures)
        assertEquals(1, received.size)
    }

    @Test
    fun theOsCanDiscoverTheServiceButOnlyNfcSystemCodeCanBindIt() {
        val info =
            service.packageManager.getServiceInfo(
                ComponentName(service, NfcHceService::class.java),
                PackageManager.GET_META_DATA,
            )
        assertTrue(info.exported)
        assertEquals(Manifest.permission.BIND_NFC_SERVICE, info.permission)
        assertTrue(info.metaData.getInt("android.nfc.cardemulation.host_apdu_service") != 0)
    }
}
