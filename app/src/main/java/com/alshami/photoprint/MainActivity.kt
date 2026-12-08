package com.alshami.photoprint

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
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

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            fileCallback?.onReceiveValue(uris.toTypedArray())
            fileCallback = null
        }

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
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = true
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
            override fun onShowFileChooser(
                webView: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    pickImages.launch("image/*")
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
            web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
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
                        copies: Int, name: String, formatsJson: String, scalingJson: String) {
            Thread {
                val res = try {
                    val f = org.json.JSONArray(formatsJson); val sc = org.json.JSONArray(scalingJson)
                    DirectPrinter.print(uri, decodeDataUrl(dataUrl), wMm, hMm, source, copies, name,
                        List(f.length()) { f.getString(it) }, List(sc.length()) { sc.getString(it) })
                } catch (e: Exception) {
                    org.json.JSONObject().put("ok", false).put("msg", "فشل الإرسال: " + (e.message ?: ""))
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
