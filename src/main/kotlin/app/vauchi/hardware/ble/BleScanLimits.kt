// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.ble

/** Native retention/admission budgets; peer selection and exchange policy remain with Core. */
data class BleScanLimits(
    val retainedDevices: Int = 256,
    val callbackEvents: Int = 128,
    val callbackBytes: Int = 128 * 1024,
) {
    init {
        require(retainedDevices in 1..4096) { "invalid BLE native-device budget" }
        require(callbackEvents in 1..1024) { "invalid BLE scan callback budget" }
        require(callbackBytes in 1..512 * 1024) { "invalid BLE scan callback byte budget" }
    }
}
