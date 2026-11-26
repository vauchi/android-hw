// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import app.vauchi.contract.Event

fun interface PreviewCameraBackend<V : Any> {
    fun open(
        request: CameraRequest,
        surface: V?,
        emit: (Event) -> Unit,
    ): AutoCloseable
}

class PreviewCameraPort<V : Any>(
    private val backend: PreviewCameraBackend<V>,
) : CameraPort {
    override fun open(
        request: CameraRequest,
        emit: (Event) -> Unit,
    ): AutoCloseable = AutoCloseable { }

    fun attachPreview(
        previewId: String,
        surface: V,
    ): AutoCloseable = AutoCloseable { }
}
