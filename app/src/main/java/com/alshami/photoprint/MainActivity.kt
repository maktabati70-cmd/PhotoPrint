package com.alshami.photoprint

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.pm.PackageManager
import android.webkit.PermissionRequest
import androidx.core.content.ContextCompat
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.graphics.PointF
import android.media.FaceDetector
import androidx.core.content.FileProvider
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.print.PrintDocumentInfo
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private var pendingPerm: ((Boolean) -> Unit)? = null
    private val askCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val p = pendingPerm; pendingPerm = null; p?.invoke(granted)
        }
    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun withCamera(then: (Boolean) -> Unit) {
        if (hasCamera()) then(true) else { pendingPerm = then; askCamera.launch(Manifest.permission.CAMERA) }
    }

    private var camUri: Uri? = null
    private val takePhoto =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val u = camUri
            fileCallback?.onReceiveValue(if (ok && u != null) arrayOf(u) else null)
            fileCallback = null
        }

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            fileCallback?.onReceiveValue(uris.toTypedArray())
            fileCallback = null
        }

    private val pdfPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) Thread { openPdf(uri) }.start()
        }

    private val sharedDir by lazy { File(cacheDir, "shared").apply { mkdirs() } }
    private val pendingJs = mutableListOf<String>()
    @Volatile private var jsReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#19202A")
        window.navigationBarColor = Color.parseColor("#19202A")

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#10141B"))
        setContentView(web)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/shared/", WebViewAssetLoader.InternalStoragePathHandler(this, sharedDir))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                openExternal(url.toString())
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            // الكاميرا الحية داخل الصفحة (معاينة المسح)
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    if (request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) && hasCamera())
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    else request.deny()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    if (params?.isCaptureEnabled == true) {
                        val dir = File(cacheDir, "camera").apply { mkdirs() }
                        val f = File(dir, "cam_${System.currentTimeMillis()}.jpg")
                        val u = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                        camUri = u
                        withCamera { ok ->
                            if (ok) takePhoto.launch(u) else { fileCallback?.onReceiveValue(null); fileCallback = null }
                        }
                    } else pickImages.launch("image/*")
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "Android")

        onBackPressedDispatcher.addCallback(this) {
            web.evaluateJavascript("(window.onAndroidBack && window.onAndroidBack()) ? 'yes' : 'no'") { r ->
                if (r == null || !r.contains("yes")) finish()
            }
        }

        if (savedInstanceState == null) {
            cleanOldShared()
            web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
            handleIntent(intent)
        } else {
            web.restoreState(savedInstanceState)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    // ---------------- استقبال الملفات المشاركة من التطبيقات الأخرى ----------------
    @Suppress("DEPRECATION")
    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val uris = ArrayList<Uri>()
        var text: String? = null
        when (i.action) {
            Intent.ACTION_SEND -> {
                (i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let { uris.add(it) }
                if (uris.isEmpty()) text = i.getStringExtra(Intent.EXTRA_TEXT)
            }
            Intent.ACTION_SEND_MULTIPLE ->
                i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
            Intent.ACTION_VIEW -> i.data?.let { uris.add(it) }
            else -> return
        }
        if (uris.isEmpty() && text.isNullOrBlank()) return
        val type = i.type
        Thread { processShared(uris, text, type) }.start()
    }

    private fun mimeOf(uri: Uri, fallback: String?): String {
        val t = try { contentResolver.getType(uri) } catch (e: Exception) { null }
        if (!t.isNullOrBlank() && t != "application/octet-stream") return t
        val n = (fileName(uri) ?: uri.lastPathSegment ?: "").lowercase()
        return when {
            n.endsWith(".pdf") -> "application/pdf"
            n.endsWith(".jpg") || n.endsWith(".jpeg") -> "image/jpeg"
            n.endsWith(".png") -> "image/png"
            n.endsWith(".webp") -> "image/webp"
            n.endsWith(".heic") || n.endsWith(".heif") -> "image/heic"
            n.endsWith(".txt") -> "text/plain"
            else -> fallback ?: ""
        }
    }

    private fun fileName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) { null }

    private fun copyToShared(uri: Uri, name: String): File {
        val f = File(sharedDir, name)
        contentResolver.openInputStream(uri)!!.use { inp -> FileOutputStream(f).use { inp.copyTo(it) } }
        return f
    }

    private fun processShared(uris: List<Uri>, text: String?, type: String?) {
        val images = JSONArray()
        var unsupported = 0
        var txt = text
        val stamp = System.currentTimeMillis()
        uris.forEachIndexed { k, u ->
            try {
                val mime = mimeOf(u, type)
                when {
                    mime == "application/pdf" -> openPdf(u)
                    mime.startsWith("image/") -> {
                        // نحول أي صيغة صورة (مثل HEIC) إلى JPEG حتى تفتح في المحرر
                        val raw = copyToShared(u, "img_${stamp}_$k.bin")
                        val bmp = BitmapFactory.decodeFile(raw.absolutePath)
                        if (bmp == null) { unsupported++; raw.delete() } else {
                            val out = File(sharedDir, "img_${stamp}_$k.jpg")
                            FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 94, it) }
                            bmp.recycle(); raw.delete()
                            images.put("https://appassets.androidplatform.net/shared/${out.name}")
                        }
                    }
                    mime.startsWith("text/") -> {
                        val t = contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) }
                        if (!t.isNullOrBlank()) txt = (txt ?: "") + t.take(2000)
                    }
                    else -> unsupported++
                }
            } catch (e: Exception) { unsupported++ }
        }
        if (images.length() > 0 || !txt.isNullOrBlank() || unsupported > 0) {
            val o = JSONObject().put("images", images).put("text", txt ?: "").put("unsupported", unsupported)
            deliver("window.onShared && window.onShared(" + JSONObject.quote(o.toString()) + ")")
        }
    }

    /** يرسل كوداً للصفحة، وينتظر إن لم تكن الصفحة جاهزة بعد */
    private fun deliver(js: String) {
        synchronized(pendingJs) {
            if (!jsReady) { pendingJs.add(js); return }
        }
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    private fun cleanOldShared() {
        val limit = System.currentTimeMillis() - 2L * 24 * 3600 * 1000
        sharedDir.listFiles()?.forEach { if (it.lastModified() < limit) it.delete() }
    }

    // ---------------- ملفات PDF ----------------
    private fun pdfFile(id: String) = File(sharedDir, "$id.pdf")

    private fun openPdf(uri: Uri) {
        deliver("window.onPdfStart && window.onPdfStart()")
        val id = "pdf" + System.currentTimeMillis()
        val res = JSONObject()
        try {
            val name = fileName(uri) ?: "ملف.pdf"
            val f = copyToShared(uri, "$id.pdf")
            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { r ->
                    val p = r.openPage(0)
                    res.put("ok", true).put("id", id).put("name", name).put("count", r.pageCount)
                        .put("w", p.width * 25.4 / 72).put("h", p.height * 25.4 / 72)
                    p.close()
                }
            }
        } catch (e: SecurityException) {
            res.put("ok", false).put("msg", "الملف محمي بكلمة سر ولا يمكن فتحه")
        } catch (e: Exception) {
            res.put("ok", false).put("msg", "تعذر فتح ملف PDF")
        }
        deliver("window.onPdf && window.onPdf(" + JSONObject.quote(res.toString()) + ")")
    }

    private fun renderPages(id: String, indexes: JSONArray): JSONObject {
        val pages = JSONArray()
        ParcelFileDescriptor.open(pdfFile(id), ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { r ->
                for (k in 0 until indexes.length()) {
                    val idx = indexes.getInt(k)
                    if (idx < 0 || idx >= r.pageCount) continue
                    val p = r.openPage(idx)
                    val wPt = p.width.toFloat(); val hPt = p.height.toFloat()
                    var scale = 220f / 72f                       // دقة 220 نقطة/إنش
                    val maxSide = 3200f
                    if (maxOf(wPt, hPt) * scale > maxSide) scale = maxSide / maxOf(wPt, hPt)
                    val bmp = Bitmap.createBitmap(
                        (wPt * scale).toInt().coerceAtLeast(1), (hPt * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888
                    )
                    bmp.eraseColor(Color.WHITE)
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    p.close()
                    val out = File(sharedDir, "${id}_$idx.jpg")
                    FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                    bmp.recycle()
                    pages.put(JSONObject().put("index", idx)
                        .put("url", "https://appassets.androidplatform.net/shared/${out.name}?t=" + out.lastModified())
                        .put("w", wPt * 25.4 / 72).put("h", hPt * 25.4 / 72))
                }
            }
        }
        return JSONObject().put("ok", true).put("pages", pages)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "لا يوجد تطبيق لفتح الرابط", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sendJs(o: org.json.JSONObject) {
        val js = "window.onDirect && window.onDirect(" + org.json.JSONObject.quote(o.toString()) + ")"
        runOnUiThread { web.evaluateJavascript(js, null) }
    }

    private fun decodeDataUrl(dataUrl: String): ByteArray {
        val comma = dataUrl.indexOf(',')
        val b64 = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
        return Base64.decode(b64, Base64.DEFAULT)
    }

    /** يختار حجم ورق قياسي إن طابق المقاس، حتى تتعرف عليه الطابعة مباشرة */
    private fun mediaFor(wMm: Double, hMm: Double): PrintAttributes.MediaSize {
        val shortMils = (minOf(wMm, hMm) / 25.4 * 1000).roundToInt()
        val longMils = (maxOf(wMm, hMm) / 25.4 * 1000).roundToInt()
        val known = listOf(
            PrintAttributes.MediaSize.ISO_A3, PrintAttributes.MediaSize.ISO_A4,
            PrintAttributes.MediaSize.ISO_A5, PrintAttributes.MediaSize.ISO_A6,
            PrintAttributes.MediaSize.ISO_B5, PrintAttributes.MediaSize.NA_LETTER,
            PrintAttributes.MediaSize.NA_LEGAL, PrintAttributes.MediaSize.NA_INDEX_4X6,
            PrintAttributes.MediaSize.NA_INDEX_3X5, PrintAttributes.MediaSize.NA_INDEX_5X8,
            PrintAttributes.MediaSize.JPN_HAGAKI
        )
        for (m in known) {
            val s = minOf(m.widthMils, m.heightMils)
            val l = maxOf(m.widthMils, m.heightMils)
            if (abs(s - shortMils) <= 40 && abs(l - longMils) <= 40) return m.asPortrait()
        }
        val label = "${fmt(minOf(wMm, hMm) / 10)}×${fmt(maxOf(wMm, hMm) / 10)} cm"
        return PrintAttributes.MediaSize("PHOTOPRINT_${shortMils}x$longMils", label, shortMils, longMils)
    }

    private fun fmt(v: Double): String {
        val r = (v * 10).roundToInt() / 10.0
        return if (r == r.toLong().toDouble()) r.toLong().toString() else r.toString()
    }

    private fun startPrint(bytes: ByteArray, wMm: Double, hMm: Double, name: String) {
        var bmp: Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: run {
            Toast.makeText(this, "تعذر تجهيز الصورة", Toast.LENGTH_SHORT).show(); return
        }
        val landscape = wMm > hMm
        // الطابعة تستقبل الورقة عمودية دائماً، فنُدير الصفحة الأفقية 90 درجة ليبقى المقاس صحيحاً
        if (landscape) {
            val m = Matrix().apply { postRotate(90f) }
            val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (r != bmp) bmp.recycle()
            bmp = r
        }
        val attrs = PrintAttributes.Builder()
            .setMediaSize(mediaFor(wMm, hMm))
            .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
            .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
            .build()
        val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
        val jobName = name.ifBlank { "PhotoPrint" }
        pm.print(jobName, ImagePrintAdapter(this, bmp, jobName), attrs)
    }

    private fun saveToDownloads(src: File, name: String, mime: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhotoPrint")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw Exception("تعذر إنشاء الملف")
            contentResolver.openOutputStream(uri)?.use { o -> src.inputStream().use { it.copyTo(o) } }
            "تم الحفظ في التنزيلات: Download/PhotoPrint/$name"
        } else {
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "PhotoPrint").apply { mkdirs() }
            val f = File(dir, name); src.copyTo(f, true)
            "تم الحفظ: ${f.absolutePath}"
        }
    }

    private fun share(files: List<File>, mime: String, title: String) {
        val uris = ArrayList(files.map { FileProvider.getUriForFile(this, "$packageName.files", it) })
        val i = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        i.type = mime
        i.clipData = ClipData.newRawUri(title, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runOnUiThread { startActivity(Intent.createChooser(i, "مشاركة").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    }

    private fun saveToGallery(bytes: ByteArray, name: String): Boolean {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60) + "_" + System.currentTimeMillis() + ".jpg"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, safe)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PhotoPrint")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
            } else {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "PhotoPrint")
                dir.mkdirs()
                FileOutputStream(File(dir, safe)).use { it.write(bytes) }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun printImage(dataUrl: String, wMm: Double, hMm: Double, name: String) {
            val bytes = try { decodeDataUrl(dataUrl) } catch (e: Exception) { return }
            runOnUiThread { startPrint(bytes, wMm, hMm, name) }
        }

        @JavascriptInterface
        fun saveImage(dataUrl: String, name: String): Boolean =
            try { saveToGallery(decodeDataUrl(dataUrl), name) } catch (e: Exception) { false }

        /** كشف الوجه بأداة أندرويد المدمجة (بدون إنترنت) */
        @JavascriptInterface
        fun detectFace(dataUrl: String) {
            Thread {
                val res = JSONObject()
                try {
                    val bytes = decodeDataUrl(dataUrl)
                    val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    val w = src.width - (src.width % 2)
                    val b = Bitmap.createBitmap(w, src.height, Bitmap.Config.RGB_565)
                    android.graphics.Canvas(b).drawBitmap(src, 0f, 0f, null)
                    val faces = arrayOfNulls<FaceDetector.Face>(5)
                    val n = FaceDetector(w, b.height, 5).findFaces(b, faces)
                    val best = faces.take(n).filterNotNull().filter { it.confidence() >= 0.3f }.maxByOrNull { it.eyesDistance() }
                    if (best != null) {
                        val p = PointF(); best.getMidPoint(p)
                        res.put("ok", true).put("x", p.x / w).put("y", p.y / b.height).put("d", best.eyesDistance() / w)
                    } else res.put("ok", false).put("msg", "لم يُعثر على وجه واضح")
                    b.recycle(); src.recycle()
                } catch (e: Exception) { res.put("ok", false).put("msg", "تعذر تحليل الصورة") }
                sendJs(res.put("type", "face"))
            }.start()
        }

        @JavascriptInterface
        fun ensureCamera() {
            runOnUiThread { withCamera { ok -> sendJs(JSONObject().put("type", "camperm").put("ok", ok)) } }
        }

        // ---------- تصدير المستند الممسوح ----------
        @JavascriptInterface
        fun docBegin(): String {
            val id = "pdf" + System.currentTimeMillis()
            File(sharedDir, id).mkdirs()
            return id
        }

        @JavascriptInterface
        fun docAddPage(id: String, dataUrl: String, wMm: Double, hMm: Double): Boolean = try {
            val dir = File(sharedDir, id)
            val n = dir.listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0
            File(dir, String.format(java.util.Locale.US, "p%03d_%.1f_%.1f.jpg", n, wMm, hMm)).writeBytes(decodeDataUrl(dataUrl))
            true
        } catch (e: Exception) { false }

        @JavascriptInterface
        fun docFinish(id: String, name: String, action: String) {
            Thread {
                val res = JSONObject().put("type", "doc")
                try {
                    val dir = File(sharedDir, id)
                    val imgs = dir.listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.name } ?: emptyList()
                    if (imgs.isEmpty()) throw Exception("لا توجد صفحات")
                    val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(60).ifBlank { "مستند" }
                    when (action) {
                        "pdf-save", "pdf-share", "pdf-print" -> {
                            val pages = imgs.map { f ->
                                val p = f.nameWithoutExtension.split("_")
                                JpegPdf.Page(f, p.getOrNull(1)?.toDoubleOrNull() ?: 210.0, p.getOrNull(2)?.toDoubleOrNull() ?: 297.0)
                            }
                            val pdf = File(sharedDir, "$id.pdf"); JpegPdf.write(pdf, pages)
                            when (action) {
                                "pdf-save" -> res.put("msg", saveToDownloads(pdf, "$safe.pdf", "application/pdf"))
                                "pdf-share" -> { share(listOf(pdf), "application/pdf", "$safe.pdf"); res.put("msg", "") }
                                else -> res.put("pdf", JSONObject().put("ok", true).put("id", id).put("name", "$safe.pdf")
                                    .put("count", pages.size).put("w", pages[0].wMm).put("h", pages[0].hMm))
                            }
                        }
                        "img-save" -> {
                            imgs.forEachIndexed { i, f -> saveToGallery(f.readBytes(), if (imgs.size > 1) "${safe}_${i + 1}" else safe) }
                            res.put("msg", "تم حفظ ${imgs.size} صورة في المعرض: Pictures/PhotoPrint")
                        }
                        "img-share" -> { share(imgs, "image/jpeg", safe); res.put("msg", "") }
                    }
                    res.put("ok", true)
                } catch (e: Exception) { res.put("ok", false).put("msg", "تعذر التصدير: " + (e.message ?: "")) }
                sendJs(res)
            }.start()
        }

        @JavascriptInterface
        fun appReady() {
            val list: List<String>
            synchronized(pendingJs) { jsReady = true; list = pendingJs.toList(); pendingJs.clear() }
            runOnUiThread { list.forEach { web.evaluateJavascript(it, null) } }
        }

        @JavascriptInterface
        fun pickPdf() {
            runOnUiThread {
                try { pdfPicker.launch(arrayOf("application/pdf")) } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "لا يوجد تطبيق لاختيار الملفات", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun renderPdfPages(id: String, indexesJson: String) {
            Thread {
                val res = try { renderPages(id, JSONArray(indexesJson)) } catch (e: Exception) {
                    JSONObject().put("ok", false).put("msg", "تعذر تحويل صفحات الملف")
                }
                sendJs(res.put("type", "pages"))
            }.start()
        }

        @JavascriptInterface
        fun printPdf(id: String, name: String) {
            val f = pdfFile(id)
            runOnUiThread {
                if (!f.exists()) { Toast.makeText(this@MainActivity, "الملف لم يعد موجوداً، افتحه من جديد", Toast.LENGTH_SHORT).show(); return@runOnUiThread }
                val pm = getSystemService(Context.PRINT_SERVICE) as PrintManager
                val count = try {
                    ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { PdfRenderer(it).use { r -> r.pageCount } }
                } catch (e: Exception) { PrintDocumentInfo.PAGE_COUNT_UNKNOWN }
                val attrs = PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                    .setColorMode(PrintAttributes.COLOR_MODE_COLOR).build()
                pm.print(name.ifBlank { "PDF" }, PdfFileAdapter(f, name, count), attrs)
            }
        }

        @JavascriptInterface
        fun directPrintPdf(uri: String, id: String, source: String, copies: Int, name: String, printerJson: String, method: String) {
            Thread {
                val res = try {
                    val f = pdfFile(id)
                    if (!f.exists()) throw Exception("الملف لم يعد موجوداً، افتحه من جديد")
                    DirectPrinter.printPdf(uri, f, source, copies, name, JSONObject(printerJson), method, cacheDir)
                } catch (e: OutOfMemoryError) {
                    JSONObject().put("ok", false).put("msg", "الذاكرة لا تكفي، جرّب الطباعة عبر النظام")
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("msg", "فشل الإرسال: " + (e.message ?: ""))
                }
                sendJs(res.put("type", "printed"))
            }.start()
        }

        @JavascriptInterface
        fun discoverPrinters() {
            Thread {
                val list = DirectPrinter.discover(this@MainActivity)
                sendJs(org.json.JSONObject().put("type", "found").put("printers", list))
            }.start()
        }

        @JavascriptInterface
        fun queryPrinter(uri: String) {
            Thread {
                val res = try { DirectPrinter.query(uri) } catch (e: Exception) {
                    org.json.JSONObject().put("ok", false).put("msg", "تعذر الاتصال بالطابعة: " + (e.message ?: ""))
                }
                sendJs(res.put("type", "info").put("uri", uri))
            }.start()
        }

        @JavascriptInterface
        fun directPrint(uri: String, dataUrl: String, wMm: Double, hMm: Double, source: String,
                        copies: Int, name: String, printerJson: String, method: String) {
            Thread {
                val res = try {
                    DirectPrinter.print(uri, decodeDataUrl(dataUrl), wMm, hMm, source, copies, name, JSONObject(printerJson), method)
                } catch (e: OutOfMemoryError) {
                    JSONObject().put("ok", false).put("msg", "الذاكرة لا تكفي لهذا المقاس، جرّب طريقة PDF")
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("msg", "فشل الإرسال: " + (e.message ?: ""))
                }
                sendJs(res.put("type", "printed"))
            }.start()
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread { openExternal(url) }
        }

        @JavascriptInterface
        fun toast(msg: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show() }
        }
    }
}
