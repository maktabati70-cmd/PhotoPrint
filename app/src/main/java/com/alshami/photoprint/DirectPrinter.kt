package com.alshami.photoprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * طباعة مباشرة إلى طابعات الشبكة (كانون GX6140 وغيرها) عبر بروتوكول IPP
 * دون الحاجة إلى تعريف أو تطبيق خدمة طباعة خارجي.
 */
object DirectPrinter {

    // ---------------- اكتشاف الطابعات في الشبكة ----------------
    fun discover(ctx: Context, seconds: Long = 5): JSONArray {
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("photoprint").apply { setReferenceCounted(false) }
        val found = java.util.Collections.synchronizedList(mutableListOf<NsdServiceInfo>())
        val out = JSONArray()
        try {
            lock.acquire()
            val listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(s: NsdServiceInfo) { found.add(s) }
                override fun onServiceLost(s: NsdServiceInfo) {}
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) {}
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
            }
            nsd.discoverServices("_ipp._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
            Thread.sleep(seconds * 1000)
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}

            val seen = HashSet<String>()
            for (s in found.toList()) {
                val r = resolve(nsd, s) ?: continue
                val addr = r.host ?: continue
                val host = if (addr is Inet4Address) addr.hostAddress else "[" + addr.hostAddress?.substringBefore('%') + "]"
                if (host == null || !seen.add(host)) continue
                val rp = r.attributes["rp"]?.let { String(it) } ?: "ipp/print"
                val model = r.attributes["ty"]?.let { String(it) } ?: r.serviceName
                out.put(JSONObject().apply {
                    put("name", r.serviceName)
                    put("model", model)
                    put("uri", "ipp://$host:${r.port}/${rp.trimStart('/')}")
                })
            }
        } catch (_: Exception) {
        } finally {
            try { lock.release() } catch (_: Exception) {}
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun resolve(nsd: NsdManager, s: NsdServiceInfo): NsdServiceInfo? {
        val latch = CountDownLatch(1)
        var res: NsdServiceInfo? = null
        try {
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { latch.countDown() }
                override fun onServiceResolved(i: NsdServiceInfo) { res = i; latch.countDown() }
            })
            latch.await(4, TimeUnit.SECONDS)
        } catch (_: Exception) {}
        return res
    }

    // ---------------- ترميز IPP ----------------
    private class W {
        val o = ByteArrayOutputStream()
        fun b(v: Int) = o.write(v and 0xFF)
        fun s(v: Int) { b(v shr 8); b(v) }
        fun i(v: Int) { b(v shr 24); b(v shr 16); b(v shr 8); b(v) }
        fun attr(tag: Int, name: String, value: ByteArray) {
            b(tag); val n = name.toByteArray(Charsets.UTF_8); s(n.size); o.write(n); s(value.size); o.write(value)
        }
        fun str(tag: Int, name: String, v: String) = attr(tag, name, v.toByteArray(Charsets.UTF_8))
        fun int(tag: Int, name: String, v: Int) =
            attr(tag, name, byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))
    }

    private const val T_OP = 0x01; private const val T_JOB = 0x02; private const val T_END = 0x03
    private const val INT = 0x21; private const val ENUM = 0x23; private const val BEG = 0x34; private const val ENDC = 0x37
    private const val MEMBER = 0x4A; private const val NAME = 0x42; private const val KEYWORD = 0x44
    private const val URI = 0x45; private const val CHARSET = 0x47; private const val LANG = 0x48; private const val MIME = 0x49

    private var reqId = 1

    private fun opHeader(op: Int, uri: String): W {
        val w = W()
        w.b(2); w.b(0); w.s(op); w.i(reqId++)
        w.b(T_OP)
        w.str(CHARSET, "attributes-charset", "utf-8")
        w.str(LANG, "attributes-natural-language", "en")
        w.str(URI, "printer-uri", uri)
        w.str(NAME, "requesting-user-name", "PhotoPrint")
        return w
    }

    private fun httpUrl(ippUri: String): String =
        ippUri.replaceFirst("ipp://", "http://").replaceFirst("ipps://", "https://")

    private fun post(ippUri: String, body: ByteArray, readTimeout: Int = 30000, docFile: java.io.File? = null): ByteArray {
        val c = URL(httpUrl(ippUri)).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 8000
        c.readTimeout = readTimeout
        c.setRequestProperty("Content-Type", "application/ipp")
        c.setFixedLengthStreamingMode(body.size.toLong() + (docFile?.length() ?: 0L))
        c.outputStream.use { o -> o.write(body); docFile?.inputStream()?.use { it.copyTo(o, 1 shl 16) } }
        val code = c.responseCode
        if (code != 200) throw Exception("HTTP $code")
        return c.inputStream.use { it.readBytes() }
    }

    private class Resp(val status: Int, val attrs: Map<String, List<Pair<Int, ByteArray>>>) {
        fun strings(n: String) = attrs[n]?.filter { it.first >= 0x40 }?.map { String(it.second, Charsets.UTF_8) } ?: emptyList()
        /** قيم الدقة (وسم 0x32): أول 4 بايت هي الدقة الأفقية بالنقطة/إنش */
        fun dpis(n: String) = attrs[n]?.filter { it.first == 0x32 && it.second.size >= 9 && it.second[8].toInt() == 3 }?.map {
            val b = it.second; (b[0].toInt() and 255 shl 24) or (b[1].toInt() and 255 shl 16) or (b[2].toInt() and 255 shl 8) or (b[3].toInt() and 255)
        } ?: emptyList()
        fun ints(n: String) = attrs[n]?.filter { it.second.size == 4 }?.map {
            val b = it.second; (b[0].toInt() and 255 shl 24) or (b[1].toInt() and 255 shl 16) or (b[2].toInt() and 255 shl 8) or (b[3].toInt() and 255)
        } ?: emptyList()
    }

    private fun parse(r: ByteArray): Resp {
        if (r.size < 8) throw Exception("رد غير صالح من الطابعة")
        val status = (r[2].toInt() and 255 shl 8) or (r[3].toInt() and 255)
        val map = LinkedHashMap<String, MutableList<Pair<Int, ByteArray>>>()
        var p = 8
        var cur = ""
        var depth = 0
        fun u16(): Int { val v = (r[p].toInt() and 255 shl 8) or (r[p + 1].toInt() and 255); p += 2; return v }
        while (p < r.size) {
            val tag = r[p++].toInt() and 255
            if (tag == T_END) break
            if (tag < 0x10) continue
            if (p + 2 > r.size) break
            val nl = u16(); val name = String(r, p, nl, Charsets.UTF_8); p += nl
            val vl = u16(); val v = r.copyOfRange(p, p + vl); p += vl
            if (tag == BEG) { if (nl > 0) cur = name; depth++; continue }
            if (tag == ENDC) { depth--; continue }
            if (depth > 0) continue           // نتجاهل محتوى المجموعات المتداخلة
            if (nl > 0) cur = name
            map.getOrPut(cur) { mutableListOf() }.add(tag to v)
        }
        return Resp(status, map)
    }

    // ---------------- معلومات الطابعة ----------------
    fun query(uri: String): JSONObject {
        val w = opHeader(0x000B, uri)
        val req = listOf("printer-make-and-model", "printer-name", "document-format-supported",
            "media-source-supported", "print-scaling-supported", "printer-state", "printer-state-reasons",
            "media-ready", "pwg-raster-document-resolution-supported", "pwg-raster-document-type-supported", "media-type-supported")
        w.str(KEYWORD, "requested-attributes", req[0])
        for (a in req.drop(1)) w.str(KEYWORD, "", a)
        w.b(T_END)
        val r = parse(post(uri, w.o.toByteArray(), 15000))
        if (r.status >= 0x0400) throw Exception("الطابعة رفضت الطلب (0x${r.status.toString(16)})")
        return JSONObject().apply {
            put("ok", true)
            put("model", r.strings("printer-make-and-model").firstOrNull() ?: r.strings("printer-name").firstOrNull() ?: "")
            put("formats", JSONArray(r.strings("document-format-supported")))
            put("sources", JSONArray(r.strings("media-source-supported")))
            put("scaling", JSONArray(r.strings("print-scaling-supported")))
            put("reasons", JSONArray(r.strings("printer-state-reasons")))
            put("ready", JSONArray(r.strings("media-ready")))
            put("state", r.ints("printer-state").firstOrNull() ?: 0)
            put("res", JSONArray(r.dpis("pwg-raster-document-resolution-supported")))
            put("types", JSONArray(r.strings("pwg-raster-document-type-supported")))
            put("mtypes", JSONArray(r.strings("media-type-supported")))
        }
    }

    // ---------------- الطباعة ----------------
    fun print(
        uri: String, jpeg: ByteArray, wMm: Double, hMm: Double, source: String,
        copies: Int, jobName: String, info: JSONObject, method: String
    ): JSONObject {
        fun list(k: String): List<String> { val a = info.optJSONArray(k) ?: return emptyList(); return List(a.length()) { a.optString(it) } }
        val formats = list("formats"); val scaling = list("scaling"); val types = list("types")
        val resA = info.optJSONArray("res"); val res = if (resA == null) emptyList() else List(resA.length()) { resA.optInt(it) }

        // الورقة تدخل الطابعة عمودية دائماً
        val pw = minOf(wMm, hMm); val ph = maxOf(wMm, hMm)
        val bytes = if (wMm > hMm) rotate90(jpeg) else jpeg

        val m = when (method) {
            "pwg", "pdf", "jpeg" -> method
            else -> when {
                formats.contains("image/pwg-raster") -> "pwg"
                formats.contains("application/pdf") || formats.isEmpty() -> "pdf"
                formats.contains("image/jpeg") -> "jpeg"
                else -> throw Exception("الطابعة لا تقبل PWG ولا PDF ولا JPEG، استخدم الطباعة عبر النظام")
            }
        }
        val noScale = if (scaling.isEmpty() || scaling.contains("none")) "none" else null
        val mtype = if (list("mtypes").contains("stationery")) "stationery" else null
        val r = when (m) {
            "pwg" -> {
                // الدقة: 300 إن وُجدت، وإلا أقرب دقة مدعومة
                val dpi = when { res.isEmpty() || res.contains(300) -> 300; else -> res.minByOrNull { kotlin.math.abs(it - 300) }!! }
                val gray = types.isNotEmpty() && types.none { it.startsWith("srgb") }
                val doc = PwgRaster.encode(bytes, pw, ph, dpi, gray)
                sendDoc(uri, doc, "image/pwg-raster", pw, ph, source, copies, jobName, noScale, mtype).put("method", "PWG ${dpi}dpi")
            }
            "pdf" -> sendDoc(uri, toPdf(bytes, pw, ph), "application/pdf", pw, ph, source, copies, jobName, noScale, mtype).put("method", "PDF")
            else -> {
                val sc = when { scaling.contains("fill") -> "fill"; scaling.isEmpty() || scaling.contains("auto") -> "auto"; else -> null }
                sendDoc(uri, setJpegDpi(bytes, pw), "image/jpeg", pw, ph, source, copies, jobName, sc, mtype).put("method", "JPEG")
            }
        }
        return r
    }

    /** طباعة ملف PDF كامل: كما هو إن قبلته الطابعة، وإلا تُحوّل صفحاته إلى PWG في مهمة واحدة */
    fun printPdf(
        uri: String, pdf: java.io.File, source: String, copies: Int, jobName: String,
        info: JSONObject, method: String, tmpDir: java.io.File
    ): JSONObject {
        fun list(k: String): List<String> { val a = info.optJSONArray(k) ?: return emptyList(); return List(a.length()) { a.optString(it) } }
        val formats = list("formats"); val scaling = list("scaling"); val types = list("types")
        val resA = info.optJSONArray("res"); val res = if (resA == null) emptyList<Int>() else List(resA.length()) { resA.optInt(it) }
        val mtype = if (list("mtypes").contains("stationery")) "stationery" else null
        val canPdf = formats.isEmpty() || formats.contains("application/pdf")
        val canPwg = formats.contains("image/pwg-raster")
        val m = when {
            method == "pdf" && canPdf -> "pdf"
            method == "jpeg" && formats.contains("image/jpeg") -> "jpeg"
            canPwg -> "pwg"
            canPdf -> "pdf"
            formats.contains("image/jpeg") -> "jpeg"
            else -> throw Exception("الطابعة لا تقبل PDF ولا PWG ولا JPEG، استخدم الطباعة عبر النظام")
        }
        val pfd = android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        val r = android.graphics.pdf.PdfRenderer(pfd)
        try {
            val n = r.pageCount
            if (n == 0) throw Exception("الملف فارغ")
            val first = r.openPage(0); val (mw, mh) = cassetteMedia(first.width * 25.4 / 72, first.height * 25.4 / 72); first.close()
            return when (m) {
                "pdf" -> {
                    val sc = when { scaling.isEmpty() || scaling.contains("fit") -> "fit"; scaling.contains("auto") -> "auto"; else -> null }
                    sendDoc(uri, null, "application/pdf", mw, mh, source, copies, jobName, sc, mtype, pdf).put("method", "PDF")
                }
                "pwg" -> {
                    val dpi = when { res.isEmpty() || res.contains(300) -> 300; else -> res.minByOrNull { kotlin.math.abs(it - 300) }!! }
                    val gray = types.isNotEmpty() && types.none { it.startsWith("srgb") }
                    val tmp = java.io.File(tmpDir, "job_${System.currentTimeMillis()}.pwg")
                    try {
                        java.io.BufferedOutputStream(java.io.FileOutputStream(tmp), 1 shl 16).use { out ->
                            out.write("RaS2".toByteArray())
                            for (i in 0 until n) {
                                val bmp = renderPage(r, i, mw, mh, dpi)
                                PwgRaster.writePage(out, bmp, mw, mh, dpi, gray, n)
                                bmp.recycle()
                            }
                        }
                        val noScale = if (scaling.isEmpty() || scaling.contains("none")) "none" else null
                        sendDoc(uri, null, "image/pwg-raster", mw, mh, source, copies, jobName, noScale, mtype, tmp).put("method", "PWG ${dpi}dpi • $n صفحة")
                    } finally { tmp.delete() }
                }
                else -> {   // صفحة صفحة كصور
                    var last = JSONObject()
                    val sc = when { scaling.contains("fill") -> "fill"; scaling.isEmpty() || scaling.contains("auto") -> "auto"; else -> null }
                    for (i in 0 until n) {
                        val bmp = renderPage(r, i, mw, mh, 200)
                        val o = java.io.ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 92, o); bmp.recycle()
                        last = sendDoc(uri, setJpegDpi(o.toByteArray(), mw), "image/jpeg", mw, mh, source, copies, "$jobName ${i + 1}", sc, mtype)
                        if (!last.optBoolean("ok")) return last
                    }
                    last.put("method", "JPEG • $n صفحة")
                }
            }
        } finally { r.close(); try { pfd.close() } catch (_: Exception) {} }
    }

    /** الدرج الأساسي يقبل A4 وLetter وA5 وB5 فقط، وغيرها يُطبع على A4 */
    private fun cassetteMedia(wMm: Double, hMm: Double): Pair<Double, Double> {
        val s = minOf(wMm, hMm); val l = maxOf(wMm, hMm)
        for ((a, b) in listOf(210.0 to 297.0, 215.9 to 279.4, 148.0 to 210.0, 176.0 to 250.0))
            if (kotlin.math.abs(s - a) < 3 && kotlin.math.abs(l - b) < 3) return a to b
        return 210.0 to 297.0
    }

    /** يرسم صفحة PDF على ورقة عمودية بالمقاس المطلوب (تُدار الصفحات الأفقية وتُوسّط) */
    private fun renderPage(r: android.graphics.pdf.PdfRenderer, i: Int, mw: Double, mh: Double, dpi: Int): Bitmap {
        val W = (mw / 25.4 * dpi).roundToInt(); val H = (mh / 25.4 * dpi).roundToInt()
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        val p = r.openPage(i)
        val pw = p.width.toFloat(); val ph = p.height.toFloat()
        val mx = Matrix()
        if (pw > ph) {
            val s = minOf(W / ph, H / pw)
            mx.postScale(s, s); mx.postRotate(90f)
            mx.postTranslate(ph * s + (W - ph * s) / 2f, (H - pw * s) / 2f)
        } else {
            val s = minOf(W / pw, H / ph)
            mx.postScale(s, s); mx.postTranslate((W - pw * s) / 2f, (H - ph * s) / 2f)
        }
        p.render(bmp, null, mx, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        p.close()
        return bmp
    }

    /** إرسال المهمة: نوع ورق عادي + الدرج الأساسي، مع تراجع تدريجي إن رفضت الطابعة بعض الخصائص */
    private fun sendDoc(
        uri: String, doc: ByteArray?, fmt: String, pw: Double, ph: Double, source: String,
        copies: Int, jobName: String, scaleMode: String?, mtype: String? = null, docFile: java.io.File? = null
    ): JSONObject {
        fun build(level: Int): ByteArray {
            val w = opHeader(0x0002, uri)
            w.str(NAME, "job-name", jobName.ifBlank { "PhotoPrint" }.take(60))
            w.str(MIME, "document-format", fmt)
            w.b(T_JOB)
            w.int(INT, "copies", copies.coerceIn(1, 99))
            w.str(KEYWORD, "print-color-mode", "color")
            if (scaleMode != null) w.str(KEYWORD, "print-scaling", scaleMode)
            if (level < 2) {
                w.attr(BEG, "media-col", ByteArray(0))
                w.str(MEMBER, "", "media-size"); w.attr(BEG, "", ByteArray(0))
                w.str(MEMBER, "", "x-dimension"); w.int(INT, "", (pw * 100).roundToInt())
                w.str(MEMBER, "", "y-dimension"); w.int(INT, "", (ph * 100).roundToInt())
                w.attr(ENDC, "", ByteArray(0))
                if (source.isNotBlank()) { w.str(MEMBER, "", "media-source"); w.str(KEYWORD, "", source) }
                if (level == 0 && mtype != null) { w.str(MEMBER, "", "media-type"); w.str(KEYWORD, "", mtype) }
                w.attr(ENDC, "", ByteArray(0))
            } else {
                w.str(KEYWORD, "media", mediaName(pw, ph))
            }
            w.b(T_END)
            if (doc != null) w.o.write(doc)
            return w.o.toByteArray()
        }
        var level = if (mtype != null) 0 else 1
        var r = parse(post(uri, build(level), 300000, docFile))
        while ((r.status == 0x040B || r.status == 0x0400) && level < 2) {
            level++
            r = parse(post(uri, build(level), 300000, docFile))
        }
        val ok = r.status < 0x0400
        return JSONObject().apply {
            put("ok", ok)
            put("status", r.status)
            put("msg", if (ok) "تم إرسال الطباعة إلى الطابعة" else statusText(r.status))
        }
    }

    private fun statusText(s: Int) = when (s) {
        0x040A -> "الطابعة لا تدعم صيغة الملف"
        0x040B -> "الطابعة لا تدعم هذا المقاس أو هذا الدرج"
        0x0507 -> "الطابعة مشغولة، حاول بعد قليل"
        0x0506 -> "الطابعة متوقفة أو لا تقبل مهام الآن"
        else -> "رفضت الطابعة المهمة (رمز 0x${s.toString(16)})"
    }

    private fun mediaName(w: Double, h: Double): String {
        fun near(a: Double, b: Double) = kotlin.math.abs(a - b) < 1.5
        return when {
            near(w, 210.0) && near(h, 297.0) -> "iso_a4_210x297mm"
            near(w, 148.0) && near(h, 210.0) -> "iso_a5_148x210mm"
            near(w, 105.0) && near(h, 148.0) -> "iso_a6_105x148mm"
            near(w, 176.0) && near(h, 250.0) -> "iso_b5_176x250mm"
            near(w, 297.0) && near(h, 420.0) -> "iso_a3_297x420mm"
            near(w, 215.9) && near(h, 279.4) -> "na_letter_8.5x11in"
            near(w, 215.9) && near(h, 355.6) -> "na_legal_8.5x14in"
            near(w, 101.6) && near(h, 152.4) -> "na_index-4x6_4x6in"
            near(w, 127.0) && near(h, 177.8) -> "na_5x7_5x7in"
            near(w, 203.2) && near(h, 254.0) -> "na_govt-letter_8x10in"
            else -> "custom_${(w * 10).roundToInt() / 10.0}x${(h * 10).roundToInt() / 10.0}mm"
        }
    }

    /** يكتب الدقة (نقطة/إنش) داخل ترويسة JFIF حتى تعرف الطابعة المقاس الحقيقي */
    private fun setJpegDpi(jpeg: ByteArray, widthMm: Double): ByteArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        if (opts.outWidth <= 0) return jpeg
        val dpi = (opts.outWidth / (widthMm / 25.4)).roundToInt().coerceIn(30, 1200)
        val b = jpeg.copyOf()
        val isJfif = b.size > 18 && b[2] == 0xFF.toByte() && b[3] == 0xE0.toByte() &&
            b[6] == 'J'.code.toByte() && b[7] == 'F'.code.toByte() && b[8] == 'I'.code.toByte() && b[9] == 'F'.code.toByte()
        if (isJfif) {
            b[13] = 1
            b[14] = (dpi shr 8).toByte(); b[15] = dpi.toByte()
            b[16] = (dpi shr 8).toByte(); b[17] = dpi.toByte()
            return b
        }
        // لا توجد ترويسة JFIF: نضيف واحدة بعد بداية الملف
        val app0 = byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0, 16, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0,
            1, 1, 1, (dpi shr 8).toByte(), dpi.toByte(), (dpi shr 8).toByte(), dpi.toByte(), 0, 0)
        return b.copyOfRange(0, 2) + app0 + b.copyOfRange(2, b.size)
    }

    private fun rotate90(jpeg: ByteArray): ByteArray {
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(90f) }, true)
        val o = ByteArrayOutputStream(); r.compress(Bitmap.CompressFormat.JPEG, 93, o)
        if (r != b) r.recycle(); b.recycle()
        return o.toByteArray()
    }

    private fun toPdf(jpeg: ByteArray, wMm: Double, hMm: Double): ByteArray {
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: throw Exception("تعذر تجهيز الصورة")
        val pw = (wMm / 25.4 * 72).roundToInt(); val ph = (hMm / 25.4 * 72).roundToInt()
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, 1).create())
        page.canvas.drawBitmap(b, null, RectF(0f, 0f, pw.toFloat(), ph.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        pdf.finishPage(page)
        val o = ByteArrayOutputStream(); pdf.writeTo(o); pdf.close(); b.recycle()
        return o.toByteArray()
    }
}
