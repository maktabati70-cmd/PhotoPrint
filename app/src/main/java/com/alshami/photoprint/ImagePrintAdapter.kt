package com.alshami.photoprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.pdf.PrintedPdfDocument
import java.io.FileOutputStream

/**
 * يرسم الصفحة الجاهزة على كامل الورقة بالمقاس الحقيقي.
 * إن غيّر المستخدم حجم الورقة في نافذة الطابعة تُوضع الصورة داخلها مع الحفاظ على النسبة.
 */
class ImagePrintAdapter(
    private val context: Context,
    private val bitmap: Bitmap,
    private val name: String
) : PrintDocumentAdapter() {

    private var attrs: PrintAttributes? = null

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?
    ) {
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled(); return
        }
        attrs = newAttributes
        val info = PrintDocumentInfo.Builder("$name.pdf")
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(1)
            .build()
        callback.onLayoutFinished(info, newAttributes != oldAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback
    ) {
        val a = attrs ?: run { callback.onWriteFailed("no attributes"); return }
        val doc = PrintedPdfDocument(context, a)
        try {
            val page = doc.startPage(0)
            val canvas = page.canvas
            val pw = page.info.pageWidth.toFloat()
            val ph = page.info.pageHeight.toFloat()

            var bmp = bitmap
            var rotated: Bitmap? = null
            val pageLand = pw > ph
            val bmpLand = bmp.width > bmp.height
            if (pageLand != bmpLand && bmp.width != bmp.height && pw != ph) {
                rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(90f) }, true)
                bmp = rotated
            }
            val scale = minOf(pw / bmp.width, ph / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val left = (pw - dw) / 2f
            val top = (ph - dh) / 2f
            canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            doc.finishPage(page)
            rotated?.recycle()

            if (cancellationSignal?.isCanceled == true) {
                callback.onWriteCancelled(); return
            }
            FileOutputStream(destination.fileDescriptor).use { doc.writeTo(it) }
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (e: Exception) {
            callback.onWriteFailed(e.message)
        } finally {
            doc.close()
        }
    }
}
