// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware.camera

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.kotest.property.Arb
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

class NativeQrDecoderTest {
    private class Frame(
        val bytes: ByteBuffer,
        val side: Int,
        val stride: Int,
        val pixelStride: Int,
    )

    private fun frame(
        text: String,
        rotation: Int = 0,
        padding: Int = 0,
        pixelStride: Int = 1,
    ): Frame {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 200, 200, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8"))
        val side = matrix.width
        val rowStride = side * pixelStride + padding
        val buffer = ByteBuffer.allocate(11 + side * rowStride).apply { position(11) }
        for (y in 0 until side) {
            for (x in 0 until side) {
                val (sx, sy) =
                    when (rotation) {
                        90 -> y to side - x - 1
                        180 -> side - x - 1 to side - y - 1
                        270 -> side - y - 1 to x
                        else -> x to y
                    }
                buffer.put(11 + y * rowStride + x * pixelStride, if (matrix[sx, sy]) 0 else 255.toByte())
            }
        }
        return Frame(buffer, side, rowStride, pixelStride)
    }

    private fun read(frame: Frame) = NativeQrDecoder.decode(frame.bytes, frame.side, frame.side, frame.stride, frame.pixelStride)

    @Test
    fun allCameraRotationsRetainThePayload() {
        for (rotation in listOf(0, 90, 180, 270)) {
            assertEquals("opaque-qr-payload", read(frame("opaque-qr-payload", rotation)))
        }
    }

    @Test
    fun stridedPlanesAndNonzeroBufferPositionsAreReadWithoutMutation() {
        val frame = frame("é😀 payload", padding = 19, pixelStride = 2)
        val before = frame.bytes.position()

        assertEquals("é😀 payload", read(frame))
        assertEquals(before, frame.bytes.position())
        assertEquals("é😀 payload", read(frame))
    }

    @Test
    fun truncatedAndOverflowingFrameDescriptionsAreRefused() {
        val bytes = ByteBuffer.allocate(16)
        for ((width, height, row, pixel) in listOf(
            listOf(0, 1, 1, 1),
            listOf(1, -1, 1, 1),
            listOf(4, 4, 4, 0),
            listOf(4, 4, -1, 1),
            listOf(4, 4, 3, 1),
            listOf(4, 4, 4, 2),
            listOf(100, 100, 100, 1),
            listOf(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE),
        )) {
            assertNull(NativeQrDecoder.decode(bytes, width, height, row, pixel))
        }
        val valid = frame("bounded-frame")
        valid.bytes.limit(valid.bytes.limit() - valid.stride)
        assertNull(read(valid))
    }

    @Test
    fun blankFramesDoNotInventObservations() {
        assertNull(NativeQrDecoder.decode(ByteBuffer.wrap(ByteArray(640 * 480) { 255.toByte() }), 640, 480, 640, 1))
    }

    @Test
    fun aValidSymbolWithDistractingInternalPatternsStillDecodes() {
        // CC-09: preserve the exact payload from property seed -7795402863180649783.
        val text =
            String(
                Base64.getDecoder().decode("L3Z0UUIgIlxHWkQ0c2kkdGRSWEU1PkpRNDVXeGlnIioicVIyYmxwYHl4J0BcMHEjdyE/bCY+RFdbbm9vJj1mKy9I"),
                Charsets.UTF_8,
            )

        assertEquals(text, read(frame(text, padding = 7)))
    }

    @Test
    fun generatedUtf8PayloadsSurviveNativeFrameDecoding() =
        runBlocking<Unit> {
            checkAll(
                100,
                Arb.string(1..128),
                Arb.element("é", "😀", "\u0000", ""),
            ) { generated, edge ->
                val text = edge + generated + edge

                assertEquals(text, read(frame(text, padding = 7)))
            }
        }
}
