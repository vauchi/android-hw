// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.content.Context
import android.view.SurfaceView
import androidx.lifecycle.LifecycleOwner
import app.vauchi.contract.Event

fun interface CameraPermissionHost {
    fun request(onResult: (Boolean) -> Unit): AutoCloseable
}

fun interface PhotoCaptureHost {
    fun capture(onResult: (ByteArray?) -> Unit): AutoCloseable
}

class AndroidCameraBackend(
    private val context: Context,
    private val owner: () -> LifecycleOwner?,
    private val permissions: CameraPermissionHost,
    private val photos: PhotoCaptureHost,
    private val onFailure: (Event) -> Unit,
) : PreviewCameraBackend<SurfaceView> {
    override fun open(
        request: CameraRequest,
        surface: SurfaceView?,
        emit: (Event) -> Unit,
    ): AutoCloseable = AutoCloseable { }
}
