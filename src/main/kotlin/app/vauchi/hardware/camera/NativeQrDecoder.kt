// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.qrcode.QRCodeMultiReader
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

object NativeQrDecoder {
    // Analysis requests 640x480; allow larger fallback frames without letting
    // a malformed plane description allocate a full-resolution sensor image.
    private const val MAX_PIXELS = 4_194_304L

    fun decode(
        data: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
    ): String? {
        if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return null
        if (width.toLong() * height > MAX_PIXELS) return null
        val rowBytes = (width - 1L) * pixelStride + 1
        if (rowBytes > rowStride) return null
        val needed = (height - 1L) * rowStride + rowBytes
        val view = data.asReadOnlyBuffer()
        if (needed > view.remaining()) return null
        val start = view.position()
        val pixels = ByteArray(width * height)
        for (y in 0 until height) {
            val sourceRow = start + y * rowStride
            val targetRow = y * width
            for (x in 0 until width) pixels[targetRow + x] = view.get(sourceRow + x * pixelStride)
        }
        val source = PlanarYUVLuminanceSource(pixels, width, height, 0, 0, width, height, false)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8", DecodeHintType.TRY_HARDER to true)
        return try {
            QRCodeReader()
                .decode(
                    bitmap,
                    hints,
                ).text
        } catch (_: ReaderException) {
            try {
                QRCodeMultiReader().decodeMultiple(bitmap, hints).firstOrNull()?.text
            } catch (_: ReaderException) {
                null
            }
        }
    }
}
