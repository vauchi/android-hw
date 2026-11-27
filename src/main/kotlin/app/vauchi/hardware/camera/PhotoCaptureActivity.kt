// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.provider.MediaStore
import app.vauchi.contract.Event

/** Private proxy with a native request code so closing a lease dismisses the camera child. */
class PhotoCaptureActivity : Activity() {
    private var request: NativePhotoCapture? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pending = intent.extras?.getBinder(REQUEST) as? NativePhotoCapture
        if (pending == null || !pending.attach(this)) {
            finish()
            return
        }
        request = pending
        if (savedInstanceState != null) return
        try {
            startActivityForResult(
                Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                    .putExtra(MediaStore.EXTRA_OUTPUT, pending.uri)
                    .apply { clipData = ClipData.newRawUri("", pending.uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION),
                CAMERA,
            )
        } catch (_: SecurityException) {
            pending.finish(error = Event.PermissionDenied("camera"))
        } catch (_: ActivityNotFoundException) {
            pending.finish(error = Event.HardwareUnavailable("camera"))
        } catch (_: Exception) {
            pending.finish(error = Event.HardwareError("camera_photo_start_failed", "camera"))
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAMERA) request?.selected(resultCode == RESULT_OK)
    }

    internal fun dismissChild() {
        try {
            finishActivity(CAMERA)
        } finally {
            finish()
        }
    }

    override fun onDestroy() {
        request?.detached(this)
        request = null
        super.onDestroy()
    }

    internal companion object {
        const val REQUEST = "app.vauchi.hardware.photo_capture"
        private const val CAMERA = 4702
    }
}
