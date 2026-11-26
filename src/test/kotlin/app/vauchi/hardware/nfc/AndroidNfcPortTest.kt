// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.app.Application
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNfcAdapter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class AndroidNfcPortTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun configureNativeDevice() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(application)).setEnabled(true)
    }

    @Test
    fun aHostWithoutAnActivityCanReceiveAndReplyThroughThePublicTypedPort() {
        val events = mutableListOf<Event>()
        val port = AndroidNfcPort(application, events::add)
        try {
            assertTrue(port.isAvailable())
            assertFalse(port.execute(Command.LocationRequest(1000u)))
            assertTrue(port.execute(Command.NfcActivate(apdus = emptyList(), payload = emptyList())))
            shadowOf(Looper.getMainLooper()).idle()
            val replies = mutableListOf<ByteArray>()
            assertTrue(NfcHceRegistry.receive(Any(), byteArrayOf(0, 0xa4.toByte(), 4, 0), replies::add))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(Event.NfcApduReceived(listOf(0u.toUByte(), 164u.toUByte(), 4u.toUByte(), 0u.toUByte()))), events)
            port.execute(Command.NfcSendApdu(apdus = listOf(listOf(0x90u.toUByte(), 0u.toUByte())), data = emptyList()))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0x90u.toUByte(), 0u.toUByte()), replies.single().map(Byte::toUByte))
        } finally {
            port.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
        port.close()
        assertFalse(port.execute(Command.NfcActivate(apdus = emptyList(), payload = emptyList())))
        assertFalse(NfcHceRegistry.receive(Any(), byteArrayOf(1), {}))
    }

    @Test
    fun missingAnActivityForReaderModeReportsUnavailableWithoutPolling() {
        val events = mutableListOf<Event>()
        val port = AndroidNfcPort(application, events::add)
        try {
            assertTrue(port.execute(Command.NfcActivate(apdus = listOf(listOf(1u.toUByte())), payload = emptyList())))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(Event.HardwareUnavailable("nfc")), events)
        } finally {
            port.close()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
