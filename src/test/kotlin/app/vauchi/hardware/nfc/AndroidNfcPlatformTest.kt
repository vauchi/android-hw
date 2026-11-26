// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.nfc

import android.app.Application
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowIsoDep
import org.robolectric.shadows.ShadowNfcAdapter
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [RawIsoDep::class])
class AndroidNfcPlatformTest {
    private class Host : NfcReaderHost {
        var discovered: ((Tag) -> Unit)? = null
        var unavailable: (() -> Unit)? = null
        var opens = 0
        var closes = 0

        override fun open(
            onTag: (Tag) -> Unit,
            onUnavailable: () -> Unit,
        ): AutoCloseable {
            opens++
            discovered = onTag
            unavailable = onUnavailable
            return AutoCloseable { closes++ }
        }
    }

    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val host = Host()
    private val main = ArrayDeque<Runnable>()
    private val io = ArrayDeque<Runnable>()
    private val delivery = ArrayDeque<Runnable>()
    private val events = mutableListOf<Event>()
    private val connection = ShadowIsoDep.newInstance()
    private var connector: (Tag) -> IsoDep? = { connection }
    private var rejectIo = false
    private var beforeQueue: () -> Unit = {}
    private val platform =
        AndroidNfcPlatform(
            application,
            host,
            Executor(main::addLast),
            Executor { task ->
                beforeQueue()
                if (rejectIo) throw RejectedExecutionException("private native state")
                io.addLast(task)
            },
            { connector(it) },
        )
    private val runtime = NfcRuntime(platform, Executor(delivery::addLast), events::add)

    @Before
    fun configureNativeDevice() {
        shadowOf(application.packageManager).setSystemFeature(PackageManager.FEATURE_NFC, true)
        ShadowNfcAdapter.setNfcHardwareExists(true)
        shadowOf(NfcAdapter.getDefaultAdapter(application)).setEnabled(true)
        shadowOf(connection).setTransceiveResponse(byteArrayOf(9, 0x90.toByte(), 0))
        RawIsoDep.writes.clear()
        RawIsoDep.connects = 0
        RawIsoDep.beforeConnect = {}
        RawIsoDep.afterConnect = {}
    }

    private fun bytes(vararg values: Int): List<UByte> = values.map(Int::toUByte)

    private fun drain(queue: ArrayDeque<Runnable>) {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    private fun activate() {
        runtime.execute(Command.NfcActivate(apdus = listOf(bytes(0, 0xa4, 4, 0), bytes(0, 0xe0, 0, 0, 1, 255)), payload = bytes(42)))
        drain(main)
    }

    private fun tap() {
        requireNotNull(host.discovered)(ShadowNfcAdapter.createMockTag())
    }

    @After
    fun releaseNativeDevice() {
        RawIsoDep.beforeConnect = {}
        RawIsoDep.afterConnect = {}
        runtime.close()
        drain(main)
        drain(io)
        drain(delivery)
    }

    @Test
    fun theReaderTransmitsPreparedFramesAndReportsEveryRawResponse() {
        assertTrue(platform.isAvailable())
        activate()
        assertEquals(1, host.opens)
        tap()
        assertTrue(RawIsoDep.writes.isEmpty())
        drain(io)
        assertEquals(listOf(bytes(0, 0xa4, 4, 0), bytes(0, 0xe0, 0, 0, 1, 255)), RawIsoDep.writes)
        assertEquals(5000, connection.timeout)
        assertTrue(connection.isConnected)
        drain(delivery)
        assertEquals(List(2) { Event.NfcApduReceived(bytes(9, 0x90, 0)) }, events)
        runtime.execute(Command.NfcSendApdu(apdus = listOf(bytes(0, 0xe0, 0, 0, 1, 8)), data = bytes(99)))
        drain(io)
        assertEquals(bytes(0, 0xe0, 0, 0, 1, 8), RawIsoDep.writes.last())
        runtime.execute(Command.NfcDeactivate)
        drain(main)
        assertFalse(connection.isConnected)
        assertEquals(1, host.closes)
    }

    @Test
    fun stoppingBeforeTheMainQueueRunsNeverAcquiresTheActivity() {
        runtime.execute(Command.NfcActivate(apdus = listOf(bytes(1)), payload = emptyList()))
        runtime.execute(Command.NfcDeactivate)
        drain(main)
        drain(io)
        assertEquals(0, host.opens)
        assertEquals(0, RawIsoDep.connects)
    }

    @Test
    fun stoppingBeforeQueuedTagWorkRunsDoesNotConnect() {
        activate()
        tap()
        runtime.execute(Command.NfcDeactivate)
        drain(io)
        drain(main)
        assertEquals(0, RawIsoDep.connects)
        assertEquals(1, host.closes)
        assertTrue(events.isEmpty())
    }

    @Test
    fun aLateConnectionAfterCancellationIsClosedWithoutTransmitting() {
        activate()
        RawIsoDep.beforeConnect = { runtime.execute(Command.NfcDeactivate) }
        tap()
        drain(io)
        drain(main)
        assertFalse(connection.isConnected)
        assertEquals(1, host.closes)
        assertTrue(RawIsoDep.writes.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun permissionRevokedDuringConnectReleasesThePartialAcquisition() {
        activate()
        RawIsoDep.afterConnect = { throw SecurityException("private native state") }
        tap()
        drain(io)
        drain(delivery)
        drain(main)
        assertFalse(connection.isConnected)
        assertEquals(1, host.closes)
        assertEquals(listOf(Event.PermissionDenied("nfc")), events)
    }

    @Test
    fun unavailableHardwareDoesNotPollOrRegisterAnHceChannel() {
        shadowOf(NfcAdapter.getDefaultAdapter(application)).setEnabled(false)
        assertFalse(platform.isAvailable())
        activate()
        drain(delivery)
        assertEquals(0, host.opens)
        assertEquals(listOf(Event.HardwareUnavailable("nfc")), events)
    }

    @Test
    fun hceUsesTheSameRuntimeAndPassesCommandsAndResponsesWithoutInterpretation() {
        runtime.execute(Command.NfcActivate(apdus = emptyList(), payload = bytes(42)))
        drain(main)
        val replies = mutableListOf<ByteArray>()
        assertTrue(NfcHceRegistry.receive(Any(), byteArrayOf(0, 0xa4.toByte(), 4, 0), replies::add))
        drain(delivery)
        assertEquals(listOf(Event.NfcApduReceived(bytes(0, 0xa4, 4, 0))), events)
        runtime.execute(Command.NfcSendApdu(apdus = listOf(bytes(9, 0x90, 0)), data = bytes(77)))
        drain(main)
        assertEquals(bytes(9, 0x90, 0), replies.single().map(Byte::toUByte))
        assertEquals(0, host.opens)
        assertTrue(io.isEmpty())
    }

    @Test
    fun lossOfTheActivityClosesItsTagAndReportsUnavailable() {
        activate()
        tap()
        drain(io)
        drain(delivery)
        events.clear()
        requireNotNull(host.unavailable)()
        drain(delivery)
        drain(main)
        assertFalse(connection.isConnected)
        assertEquals(1, host.closes)
        assertEquals(listOf(Event.HardwareUnavailable("nfc")), events)
    }

    @Test
    fun nativeTagCallbacksAfterCloseDoNotTouchTheShutDownWorker() {
        activate()
        runtime.close()
        rejectIo = true
        tap()
        drain(main)
        assertTrue(io.isEmpty())
        assertTrue(events.isEmpty())
        assertEquals(1, host.closes)
    }

    @Test
    fun rejectionRacingNativeCallbackAdmissionIsASafeCancellation() {
        activate()
        beforeQueue = { runtime.close() }
        rejectIo = true
        tap()
        drain(main)
        assertTrue(events.isEmpty())
        assertEquals(0, RawIsoDep.connects)
        assertEquals(1, host.closes)
    }

    @Test
    fun anUnavailableWorkerReportsASanitizedErrorAndReleasesTheActivity() {
        activate()
        rejectIo = true
        tap()
        drain(delivery)
        drain(main)
        assertEquals(listOf(Event.HardwareError(error = "nfc_io_failed", transport = "nfc")), events)
        assertEquals(1, host.closes)
    }
}
