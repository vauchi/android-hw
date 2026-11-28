// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import android.net.Network
import java.net.InetAddress
import java.net.InetSocketAddress

internal class DirectNsdEndpoint(
    val socketAddress: InetSocketAddress,
    val network: Network?,
) {
    val address: InetAddress get() = socketAddress.address
    val port: Int get() = socketAddress.port
}
