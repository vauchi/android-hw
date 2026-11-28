// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import org.json.JSONObject
import java.security.MessageDigest

internal object PreparedBleFixtures {
    fun peripheral(): Command.BleStartAdvertising = command(0) as Command.BleStartAdvertising

    fun central(): Command.BleConnect = command(1) as Command.BleConnect

    private fun command(index: Int): Command {
        // The shared fixture is copied unchanged from contract tag v0.103.0.
        val bytes = checkNotNull(javaClass.getResourceAsStream("/contract/prepared_ble_v1.json")).use { it.readBytes() }
        val checksum = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        check(checksum == "27e43661171531aa7d9f3adb412f90267b7d7ffb053b805b9e6b1384d66f0f19") {
            "Published SDK 103 prepared BLE fixture changed"
        }
        return ContractJson.decodeCommand(
            JSONObject(String(bytes, Charsets.UTF_8)).getJSONArray("commands").getJSONObject(index).toString(),
        )
    }
}
