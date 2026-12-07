package com.projcast.phone.data

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.nio.ByteBuffer

object QrFrameDecoder {

    private val decodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
    )

    fun extractTightYPlane(
        planeBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int
    ): ByteArray {
        if (width <= 0 || height <= 0 || rowStride < width || pixelStride <= 0 ||
            width.toLong() * height.toLong() > 16_000_000L
        ) {
            return ByteArray(0)
        }
        val dup = planeBuffer.duplicate()
        dup.rewind()
        val out = ByteArray(width * height)
        if (pixelStride == 1 && rowStride == width && dup.remaining() >= out.size) {
            dup.get(out, 0, out.size)
            return out
        }

        val limit = dup.limit()
        for (y in 0 until height) {
            val rowStart = y * rowStride
            val outOffset = y * width
            if (pixelStride == 1) {
                if (rowStart + width <= limit) {
                    dup.position(rowStart)
                    dup.get(out, outOffset, width)
                }
            } else {
                for (x in 0 until width) {
                    val idx = rowStart + x * pixelStride
                    if (idx < limit) {
                        out[outOffset + x] = dup.get(idx)
                    }
                }
            }
        }
        return out
    }

    fun decodeLuminance(yData: ByteArray, width: Int, height: Int): String? {
        if (width <= 0 || height <= 0 || yData.size < width * height) return null
        val reader = QRCodeReader()

        val cropW = ((width * 3) / 4).coerceAtLeast(1)
        val cropH = ((height * 3) / 4).coerceAtLeast(1)
        val cropLeft = (width - cropW) / 2
        val cropTop = (height - cropH) / 2

        val croppedSource = PlanarYUVLuminanceSource(
            yData,
            width,
            height,
            cropLeft,
            cropTop,
            cropW,
            cropH,
            false
        )
        tryDecode(reader, BinaryBitmap(HybridBinarizer(croppedSource)))?.let { return it }

        val fullSource = PlanarYUVLuminanceSource(
            yData,
            width,
            height,
            0,
            0,
            width,
            height,
            false
        )
        tryDecode(reader, BinaryBitmap(HybridBinarizer(fullSource)))?.let { return it }
        tryDecode(reader, BinaryBitmap(GlobalHistogramBinarizer(fullSource)))?.let { return it }

        return null
    }

    private fun tryDecode(reader: QRCodeReader, bitmap: BinaryBitmap): String? {
        return try {
            reader.decode(bitmap, decodeHints)?.text
        } catch (_: Throwable) {
            null
        } finally {
            reader.reset()
        }
    }
}
