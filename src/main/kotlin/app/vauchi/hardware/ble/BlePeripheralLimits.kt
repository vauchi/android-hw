// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

/** Native resource budgets; Core retains exchange retry and deadline policy. */
data class BlePeripheralLimits(
    val peers: Int = 8,
    val pendingWrites: Int = 2048,
    val pendingBytes: Int = 1024 * 1024,
    val callbackEvents: Int = 128,
    val callbackBytes: Int = 64 * 1024,
) {
    init {
        require(peers in 1..32) { "invalid BLE peer budget" }
        require(pendingWrites in 1..4096) { "invalid BLE write budget" }
        require(pendingBytes in 1..2 * 1024 * 1024) { "invalid BLE byte budget" }
        require(callbackEvents in 1..1024) { "invalid BLE callback budget" }
        require(callbackBytes in 1..512 * 1024) { "invalid BLE callback byte budget" }
    }
}
