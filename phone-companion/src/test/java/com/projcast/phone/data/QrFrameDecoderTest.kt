package com.projcast.phone.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer

class QrFrameDecoderTest {

    @Test
    fun `decodeLuminance decodes tightly packed and strided Y-plane QR frames`() {
        val fp = "a".repeat(64)
        val payloadText = "projcast://pair?ip=10.0.0.33&port=8443&code=ABCD-2345&fp=$fp"
        val width = 320
        val height = 320
        val matrix = QRCodeWriter().encode(
            payloadText,
            BarcodeFormat.QR_CODE,
            width,
            height,
            mapOf(EncodeHintType.MARGIN to 2)
        )

        val tightY = ByteArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                tightY[rowOffset + x] = if (matrix[x, y]) 0x10.toByte() else 0xEB.toByte()
            }
        }

        val decodedDirect = QrFrameDecoder.decodeLuminance(tightY, width, height)
        assertEquals(payloadText, decodedDirect)
        assertNotNull(PairingQrParser.parse(decodedDirect))

        // Simulate padded Camera2 YUV rowStride > width
        val rowStride = width + 32
        val padded = ByteArray(rowStride * height) { 0x7F.toByte() }
        for (y in 0 until height) {
            System.arraycopy(tightY, y * width, padded, y * rowStride, width)
        }
        val extracted = QrFrameDecoder.extractTightYPlane(
            planeBuffer = ByteBuffer.wrap(padded),
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = 1
        )
        val decodedFromStrided = QrFrameDecoder.decodeLuminance(extracted, width, height)
        assertEquals(payloadText, decodedFromStrided)

        assertEquals(0, QrFrameDecoder.extractTightYPlane(ByteBuffer.wrap(padded), 0, 10, 10, 1).size)
        assertEquals(0, QrFrameDecoder.extractTightYPlane(ByteBuffer.wrap(padded), 10, 10, 5, 1).size)
        assertEquals(0, QrFrameDecoder.extractTightYPlane(ByteBuffer.wrap(padded), 10, 10, 10, 0).size)
    }
}
