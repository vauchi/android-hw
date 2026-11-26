// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.storage

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.Command
import app.vauchi.contract.Event
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35], shadows = [StateEditorDevice::class])
class AndroidRestorableStatePortTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val events = mutableListOf<Event>()
    private val port = AndroidRestorableStatePort(application, events::add)

    @After
    fun releaseFault() {
        StateEditorDevice.refuseCommit = false
    }

    @Test
    fun absentStateRemainsAbsentAndUnrelatedCommandsAreNotAccepted() {
        assertNull(port.read())
        assertFalse(port.execute(Command.BleStopScanning))
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun stateIsReplacedWholeAndSurvivesARecreatedNativePort() {
        assertTrue(port.execute(Command.SaveRestorableState("old")))
        val opaque = "not JSON: ../vault/é😀\u0000\r\n"
        assertTrue(port.execute(Command.SaveRestorableState(opaque)))
        assertEquals(opaque, AndroidRestorableStatePort(application, events::add).read())
        assertTrue(port.execute(Command.SaveRestorableState("")))
        assertEquals("", AndroidRestorableStatePort(application, events::add).read())
        assertEquals(emptyList<Event>(), events)
    }

    @Test
    fun generatedOpaqueUtf8StateSurvivesNativeStorageWithoutInterpretation() =
        runBlocking<Unit> {
            checkAll(100, Arb.string(0..512), Arb.element("é", "😀", "\u0000", "")) { generated, edge ->
                val state = edge + generated + edge
                assertTrue(port.execute(Command.SaveRestorableState(state)))
                assertEquals(state, AndroidRestorableStatePort(application, events::add).read())
                assertEquals(emptyList<Event>(), events)
            }
        }

    @Test
    fun aRefusedCommitReportsFailureAndALaterExplicitSaveCanSucceed() {
        assertTrue(port.execute(Command.SaveRestorableState("kept")))
        StateEditorDevice.refuseCommit = true
        assertTrue(port.execute(Command.SaveRestorableState("new")))
        assertEquals(listOf(Event.HardwareError(error = "state_save_failed", transport = "storage")), events)
        assertEquals("kept", AndroidRestorableStatePort(application, events::add).read())
        StateEditorDevice.refuseCommit = false
        assertTrue(port.execute(Command.SaveRestorableState("new")))
        assertEquals("new", AndroidRestorableStatePort(application, events::add).read())
        assertEquals(1, events.size)
    }

    @Test
    fun invalidNativeUtf16CannotSilentlyReplaceAnExistingUtf8Value() {
        assertTrue(port.execute(Command.SaveRestorableState("kept")))
        for (invalid in listOf("\uD800", "\uDC00")) {
            assertTrue(port.execute(Command.SaveRestorableState(invalid)))
            assertEquals("kept", port.read())
        }
        assertEquals(List(2) { Event.HardwareError(error = "state_save_failed", transport = "storage") }, events)
    }

    private fun nativeContext(transform: (SharedPreferences) -> SharedPreferences): Context =
        object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = transform(super.getSharedPreferences(name, mode))
        }

    @Test
    fun nativeAccessExceptionsReportSanitizedErrorsWithoutPayloadOrPaths() {
        val unavailable = nativeContext { throw SecurityException("sensitive-native-description /private/vault") }
        val failing = AndroidRestorableStatePort(unavailable, events::add)
        assertTrue(failing.execute(Command.SaveRestorableState("secret-state")))
        assertNull(failing.read())
        assertEquals(
            listOf(
                Event.HardwareError(error = "state_save_failed", transport = "storage"),
                Event.HardwareError(error = "state_read_failed", transport = "storage"),
            ),
            events,
        )
    }

    @Test
    fun damagedNativeStorageIsNotHandedToCoreAsAnInventedValue() {
        for (damaged in listOf("***", "/w==")) {
            val altered =
                nativeContext { preferences ->
                    object : SharedPreferences by preferences {
                        override fun getString(
                            key: String?,
                            default: String?,
                        ): String = damaged
                    }
                }
            assertNull(AndroidRestorableStatePort(altered, events::add).read())
        }
        assertEquals(List(2) { Event.HardwareError(error = "state_read_failed", transport = "storage") }, events)
    }
}
