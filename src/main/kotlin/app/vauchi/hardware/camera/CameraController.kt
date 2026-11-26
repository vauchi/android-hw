// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.CameraPurpose
import app.vauchi.contract.Command
import app.vauchi.contract.Event

data class CameraRequest(
    val previewId: String,
    val purpose: CameraPurpose,
    val useFront: Boolean,
) {
    override fun toString(): String = "CameraRequest"
}

fun interface CameraPort {
    fun open(
        request: CameraRequest,
        emit: (Event) -> Unit,
    ): AutoCloseable
}

class CameraController(
    private val port: CameraPort,
    private val onEvent: (Event) -> Unit,
) : AutoCloseable {
    fun execute(command: Command): Boolean = false

    override fun close() = Unit
}
