package com.alshami.photoprint

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.roundToInt

/**
 * ترميز PWG Raster (المعيار الإلزامي لطابعات IPP Everywhere).
 * المقاس المطبوع = عدد البكسلات ÷ الدقة، فلا تستطيع الطابعة تصغيره أو تكبيره.
 * الثوابت مطابقة لمرمّز Chromium (components/pwg_encoder).
 */
object PwgRaster {

    private class Buf(cap: Int) {
        var a = ByteArray(cap); var n = 0
        fun b(v: Int) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v.toByte() }
        fun bytes(src: ByteArray) { for (x in src) b(x.toInt()) }
        fun result() = a.copyOf(n)
    }

    private fun putInt(h: ByteArray, off: Int, v: Int) {
        h[off] = (v shr 24).toByte(); h[off + 1] = (v shr 16).toByte(); h[off + 2] = (v shr 8).toByte(); h[off + 3] = v.toByte()
    }

    fun encode(jpeg: ByteArray, wMm: Double, hMm: Double, dpi: Int, gray: Boolean): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw Exception("تعذر تجهيز الصورة")
        val w = (wMm / 25.4 * dpi).roundToInt()
        val h = (hMm / 25.4 * dpi).roundToInt()
        val bmp = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true).also { if (it != src) src.recycle() }

        val nc = if (gray) 1 else 3
        val hd = ByteArray(1796)
        "PwgRaster".toByteArray().copyInto(hd, 0)
        putInt(hd, 276, dpi); putInt(hd, 280, dpi)                       // HWResolution
        putInt(hd, 352, (wMm / 25.4 * 72).roundToInt())                  // PageSize بالنقاط
        putInt(hd, 356, (hMm / 25.4 * 72).roundToInt())
        putInt(hd, 372, w); putInt(hd, 376, h)                           // Width, Height
        putInt(hd, 384, 8); putInt(hd, 388, 8 * nc)                      // BitsPerColor, BitsPerPixel
        putInt(hd, 392, w * nc)                                          // BytesPerLine
        putInt(hd, 396, 0)                                               // ColorOrder: chunky
        putInt(hd, 400, if (gray) 18 else 19)                            // ColorSpace: sGray / sRGB
        putInt(hd, 420, nc)                                              // NumColors
        putInt(hd, 452, 1)                                               // TotalPageCount
        putInt(hd, 456, 1); putInt(hd, 460, 1)                           // CrossFeed / Feed transform
        putInt(hd, 472, w); putInt(hd, 476, h)                           // ImageBox right/bottom

        val out = Buf(maxOf(1 shl 20, w * h / 3))
        out.bytes("RaS2".toByteArray())
        out.bytes(hd)

        val row = IntArray(w); val next = IntArray(w)
        fun px(c: Int) {
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if (gray) out.b((r * 299 + g * 587 + b * 114) / 1000) else { out.b(r); out.b(g); out.b(b) }
        }
        var y = 0
        bmp.getPixels(row, 0, w, 0, 0, w, 1)
        while (y < h) {
            var rep = 1
            while (y + rep < h && rep < 256) {
                bmp.getPixels(next, 0, w, 0, y + rep, w, 1)
                if (!next.contentEquals(row)) break
                rep++
            }
            out.b(rep - 1)
            var i = 0
            while (i < w) {
                if (i + 1 < w && row[i] == row[i + 1]) {
                    var n = 2
                    while (i + n < w && n < 128 && row[i + n] == row[i]) n++
                    out.b(n - 1); px(row[i]); i += n
                } else {
                    var n = 1
                    while (i + n < w && n < 128 && !(i + n + 1 < w && row[i + n] == row[i + n + 1])) n++
                    out.b(257 - n); for (k in 0 until n) px(row[i + k]); i += n
                }
            }
            y += rep
            if (y < h) bmp.getPixels(row, 0, w, 0, y, w, 1)
        }
        bmp.recycle()
        return out.result()
    }
}
