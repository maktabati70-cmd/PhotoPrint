package com.alshami.photoprint

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * ترميز PWG Raster (المعيار الإلزامي لطابعات IPP Everywhere).
 * المقاس المطبوع = عدد البكسلات ÷ الدقة، فلا تستطيع الطابعة تصغيره أو تكبيره.
 * الثوابت مطابقة لمرمّز Chromium (components/pwg_encoder).
 * الملف: "RaS2" مرة واحدة، ثم لكل صفحة ترويسة 1796 بايت وبياناتها.
 */
object PwgRaster {

    private fun putInt(h: ByteArray, off: Int, v: Int) {
        h[off] = (v shr 24).toByte(); h[off + 1] = (v shr 16).toByte(); h[off + 2] = (v shr 8).toByte(); h[off + 3] = v.toByte()
    }

    /** صورة واحدة (JPEG) إلى ملف PWG من صفحة واحدة */
    fun encode(jpeg: ByteArray, wMm: Double, hMm: Double, dpi: Int, gray: Boolean): ByteArray {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw Exception("تعذر تجهيز الصورة")
        val w = (wMm / 25.4 * dpi).roundToInt()
        val h = (hMm / 25.4 * dpi).roundToInt()
        val bmp = if (src.width == w && src.height == h) src else Bitmap.createScaledBitmap(src, w, h, true).also { if (it != src) src.recycle() }
        val out = ByteArrayOutputStream(maxOf(1 shl 20, w * h / 3))
        out.write("RaS2".toByteArray())
        writePage(out, bmp, wMm, hMm, dpi, gray, 1)
        bmp.recycle()
        return out.toByteArray()
    }

    /** يكتب صفحة واحدة (ترويسة + صفوف مضغوطة). الصورة يجب أن تكون بالمقاس الحقيقي عند هذه الدقة */
    fun writePage(out: OutputStream, bmp: Bitmap, wMm: Double, hMm: Double, dpi: Int, gray: Boolean, total: Int) {
        val w = bmp.width; val h = bmp.height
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
        putInt(hd, 452, total)                                           // TotalPageCount
        putInt(hd, 456, 1); putInt(hd, 460, 1)                           // CrossFeed / Feed transform
        putInt(hd, 472, w); putInt(hd, 476, h)                           // ImageBox right/bottom
        out.write(hd)

        val buf = ByteArray(w * (nc + 1) + 16)
        var n = 0
        fun px(c: Int) {
            val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            if (gray) buf[n++] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
            else { buf[n++] = r.toByte(); buf[n++] = g.toByte(); buf[n++] = b.toByte() }
        }
        val row = IntArray(w); val next = IntArray(w)
        var y = 0
        bmp.getPixels(row, 0, w, 0, 0, w, 1)
        while (y < h) {
            var rep = 1
            while (y + rep < h && rep < 256) {
                bmp.getPixels(next, 0, w, 0, y + rep, w, 1)
                if (!next.contentEquals(row)) break
                rep++
            }
            n = 0
            buf[n++] = (rep - 1).toByte()
            var i = 0
            while (i < w) {
                if (i + 1 < w && row[i] == row[i + 1]) {
                    var k = 2
                    while (i + k < w && k < 128 && row[i + k] == row[i]) k++
                    buf[n++] = (k - 1).toByte(); px(row[i]); i += k
                } else {
                    var k = 1
                    while (i + k < w && k < 128 && !(i + k + 1 < w && row[i + k] == row[i + k + 1])) k++
                    buf[n++] = (257 - k).toByte(); for (j in 0 until k) px(row[i + j]); i += k
                }
            }
            out.write(buf, 0, n)
            y += rep
            if (y < h) bmp.getPixels(row, 0, w, 0, y, w, 1)
        }
    }
}
