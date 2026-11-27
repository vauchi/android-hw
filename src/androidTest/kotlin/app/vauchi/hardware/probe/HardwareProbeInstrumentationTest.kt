// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.probe

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

// Feature: contact_exchange.feature @exchange; sync_updates.feature @sync
@RunWith(AndroidJUnit4::class)
class HardwareProbeInstrumentationTest {
    private fun releasedWakeups(): List<Command.ScheduleWakeup> {
        val bytes =
            InstrumentationRegistry
                .getInstrumentation()
                .context.assets
                .open("contract/screen_catalog_v1.json")
                .use { it.readBytes() }
        assertEquals(
            "308033374553c9c9b6b5f14878c0a83c0e928e3b0f88bddf3f0f9f4a848c5944",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        )
        val screens = JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("screens")
        assertEquals(61, screens.length())
        return buildList {
            for (screenIndex in 0 until screens.length()) {
                val commands = screens.getJSONObject(screenIndex).getJSONArray("commands")
                for (commandIndex in 0 until commands.length()) {
                    val json = commands.getJSONObject(commandIndex)
                    if (json.has("ScheduleWakeup")) {
                        add(ContractJson.decodeCommand(json.toString()) as Command.ScheduleWakeup)
                    }
                }
            }
        }.also { assertEquals(listOf(30000u, 103u), it.map(Command.ScheduleWakeup::delayMillis)) }
    }

    @Test
    fun releasedCommandReachesTheNativeExecutorAndReturnsOneTypedEvent() {
        val command = releasedWakeups().single { it.delayMillis == 103u }
        lateinit var host: HardwareProbeActivity
        ActivityScenario.launch(HardwareProbeActivity::class.java).use { scenario ->
            scenario.onActivity {
                host = it
                assertTrue(host.execute(command))
            }
            assertEquals(Event.WakeupFired, host.awaitObservation(5000))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertNull(host.pollObservation())
        }
        assertFalse(host.execute(command))
        assertNull(host.pollObservation())
    }

    @Test
    fun closingTheHostCancelsPendingWorkAndRefusesReacquisition() {
        val command = releasedWakeups().single { it.delayMillis == 30000u }
        lateinit var host: HardwareProbeActivity
        ActivityScenario.launch(HardwareProbeActivity::class.java).use { scenario ->
            scenario.onActivity {
                host = it
                assertTrue(host.execute(command))
                assertNull(host.pollObservation())
            }
        }
        assertNull(host.awaitObservation(1000))
        assertFalse(host.execute(command))
        assertNull(host.pollObservation())
    }
}
