// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.network

import app.vauchi.contract.NetworkCost

internal interface NetworkCostPlatform {
    fun currentCost(): NetworkCost

    fun observe(onCost: (NetworkCost) -> Unit): AutoCloseable
}
