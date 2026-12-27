package com.alshami.photoprint

import android.graphics.BitmapFactory
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/** كاتب PDF صغير: كل صفحة صورة JPEG مضمّنة كما هي (بلا إعادة ضغط) بالمقاس المطلوب */
object JpegPdf {
    class Page(val jpeg: File, val wMm: Double, val hMm: Double)

    fun write(out: File, pages: List<Page>) {
        val n = pages.size
        val total = 2 + n * 3
        val offs = LongArray(total + 1)
        var pos = 0L
        BufferedOutputStream(FileOutputStream(out)).use { bos ->
            fun w(s: String) { val b = s.toByteArray(Charsets.ISO_8859_1); bos.write(b); pos += b.size }
            fun obj(id: Int) { offs[id] = pos; w("$id 0 obj\n") }
            fun f(v: Double) = String.format(Locale.US, "%.2f", v)

            w("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n")
            obj(1); w("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
            obj(2); w("<< /Type /Pages /Kids [" + (0 until n).joinToString(" ") { "${3 + it * 3} 0 R" } + "] /Count $n >>\nendobj\n")
            pages.forEachIndexed { i, p ->
                val pid = 3 + i * 3; val iid = pid + 1; val cid = pid + 2
                val bytes = p.jpeg.readBytes()
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                val iw = o.outWidth.coerceAtLeast(1); val ih = o.outHeight.coerceAtLeast(1)
                val pw = p.wMm / 25.4 * 72; val ph = p.hMm / 25.4 * 72
                val sc = minOf(pw / iw, ph / ih)
                val dw = iw * sc; val dh = ih * sc
                val content = "q ${f(dw)} 0 0 ${f(dh)} ${f((pw - dw) / 2)} ${f((ph - dh) / 2)} cm /Im0 Do Q\n"
                obj(pid); w("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${f(pw)} ${f(ph)}] /Resources << /XObject << /Im0 $iid 0 R >> >> /Contents $cid 0 R >>\nendobj\n")
                obj(iid); w("<< /Type /XObject /Subtype /Image /Width $iw /Height $ih /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${bytes.size} >>\nstream\n")
                bos.write(bytes); pos += bytes.size
                w("\nendstream\nendobj\n")
                obj(cid); w("<< /Length ${content.length} >>\nstream\n$content" + "endstream\nendobj\n")
            }
            val xref = pos
            w("xref\n0 ${total + 1}\n0000000000 65535 f \n")
            for (id in 1..total) w(String.format(Locale.US, "%010d 00000 n \n", offs[id]))
            w("trailer\n<< /Size ${total + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        }
    }
}
