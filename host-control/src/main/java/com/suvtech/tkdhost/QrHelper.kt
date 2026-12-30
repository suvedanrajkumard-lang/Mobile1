package com.suvtech.tkdhost

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream

object QrHelper {
    private fun encodeMatrix(text: String) =
        QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            0,
            0,
            mapOf(
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                EncodeHintType.MARGIN to 2,
                EncodeHintType.CHARACTER_SET to "UTF-8"
            )
        )

    fun toPngBytes(text: String, scale: Int = 8): ByteArray {
        val matrix = encodeMatrix(text)
        val w = matrix.width
        val h = matrix.height
        val outW = w * scale
        val outH = h * scale
        val pixels = IntArray(outW * outH)
        val dark = Color.rgb(5, 9, 18)
        val light = Color.WHITE
        for (y in 0 until h) {
            for (x in 0 until w) {
                val color = if (matrix.get(x, y)) dark else light
                val baseY = y * scale
                val baseX = x * scale
                for (dy in 0 until scale) {
                    val rowOff = (baseY + dy) * outW + baseX
                    for (dx in 0 until scale) {
                        pixels[rowOff + dx] = color
                    }
                }
            }
        }
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    fun toSvg(text: String, boxPx: Int = 260): String {
        val matrix = encodeMatrix(text)
        val w = matrix.width
        val h = matrix.height
        val sb = StringBuilder(w * h * 6)
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $w $h\" width=\"$boxPx\" height=\"$boxPx\" shape-rendering=\"crispEdges\">")
        sb.append("<rect width=\"$w\" height=\"$h\" fill=\"#FFFFFF\"/>")
        sb.append("<path fill=\"#050912\" d=\"")
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (matrix.get(x, y)) {
                    sb.append("M").append(x).append(",").append(y).append("h1v1h-1z")
                }
            }
        }
        sb.append("\"/></svg>")
        return sb.toString()
    }
}
