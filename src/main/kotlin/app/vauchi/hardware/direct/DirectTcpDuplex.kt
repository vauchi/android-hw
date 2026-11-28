// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.direct

import java.io.InputStream
import java.io.OutputStream

internal interface DirectTcpDuplex : AutoCloseable {
    val input: InputStream
    val output: OutputStream
}
