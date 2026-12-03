package com.aurora.player

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.FilterInputStream

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var running = false
    private var loaded = false
    private val host = "app.local"

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#020817")
        window.navigationBarColor = Color.parseColor("#020817")
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#020817"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = serve(r)
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                    chooser?.onReceiveValue(null); chooser = cb
                    return try { startActivityForResult(p.createIntent(), 7); true } catch (e: Exception) { chooser = null; false }
                }
            }
        }
        setContentView(web)

        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            need += Manifest.permission.READ_MEDIA_AUDIO
            need += Manifest.permission.POST_NOTIFICATIONS
        } else need += Manifest.permission.READ_EXTERNAL_STORAGE
        val miss = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (miss.isEmpty()) load() else requestPermissions(miss.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) { load() }

    private fun load() {
        if (loaded) return
        loaded = true
        web.loadUrl("https://$host/index.html")
    }

    override fun onActivityResult(rc: Int, res: Int, d: Intent?) {
        if (rc == 7) { chooser?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, d)); chooser = null }
        else super.onActivityResult(rc, res, d)
    }

    // Voltar apenas minimiza, para a música continuar tocando.
    override fun onBackPressed() { moveTaskToBack(true) }

    override fun onDestroy() {
        stopService(Intent(this, KeepAlive::class.java))
        web.destroy()
        super.onDestroy()
    }

    /** Funções chamadas pela página (window.Android). */
    inner class Bridge {
        @JavascriptInterface
        fun listSongs(): String {
            val out = JSONArray()
            try {
                val q29 = Build.VERSION.SDK_INT >= 29
                val col = if (q29) MediaStore.Audio.Media.RELATIVE_PATH else MediaStore.Audio.Media.DATA
                val arg = if (q29) "Download/%" else "%/Download/%"
                contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST),
                    "$col LIKE ?", arrayOf(arg), MediaStore.Audio.Media.TITLE + " COLLATE NOCASE"
                )?.use { c ->
                    while (c.moveToNext()) out.put(
                        JSONObject().put("id", c.getLong(0)).put("title", c.getString(1) ?: "?")
                            .put("artist", c.getString(2)?.takeIf { it != "<unknown>" } ?: "Desconhecido")
                    )
                }
            } catch (e: Exception) { }
            return out.toString()
        }

        @JavascriptInterface
        fun playing(p: Boolean) {
            runOnUiThread {
                val i = Intent(this@MainActivity, KeepAlive::class.java)
                try {
                    if (p && !running) { startForegroundService(i); running = true }
                    else if (!p && running) { stopService(i); running = false }
                } catch (e: Exception) { }
            }
        }
    }

    private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    /** Serve a página e os áudios (com suporte a Range, necessário para avançar/voltar a música). */
    private fun serve(r: WebResourceRequest): WebResourceResponse? {
        if (r.url.host != host) return null
        val p = r.url.path ?: "/"
        if (p.startsWith("/audio/")) return audio(p.removePrefix("/audio/").toLongOrNull() ?: return notFound(), r)
        if (p == "/" || p == "/index.html") return WebResourceResponse("text/html", "utf-8", assets.open("index.html"))
        return notFound()
    }

    private fun audio(id: Long, r: WebResourceRequest): WebResourceResponse {
        return try {
            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            val pfd = contentResolver.openFileDescriptor(uri, "r") ?: return notFound()
            val size = pfd.statSize
            val mime = contentResolver.getType(uri) ?: "audio/mpeg"
            val rng = r.requestHeaders["Range"]
            var s = 0L
            var e = size - 1
            if (rng != null && rng.startsWith("bytes=")) {
                val pr = rng.substring(6).split("-")
                s = pr[0].toLongOrNull() ?: 0L
                e = pr.getOrNull(1)?.toLongOrNull() ?: (size - 1)
                if (e > size - 1) e = size - 1
            }
            val fis = FileInputStream(pfd.fileDescriptor)
            fis.channel.position(s)
            val len = e - s + 1
            val stream = object : FilterInputStream(fis) {
                var left = len
                override fun read(): Int {
                    if (left <= 0) return -1
                    val c = super.read(); if (c >= 0) left--; return c
                }
                override fun read(b: ByteArray, o: Int, l: Int): Int {
                    if (left <= 0) return -1
                    val n = super.read(b, o, minOf(l.toLong(), left).toInt()); if (n > 0) left -= n; return n
                }
                override fun close() { super.close(); pfd.close() }
            }
            val h = mutableMapOf("Accept-Ranges" to "bytes", "Content-Length" to len.toString())
            if (rng != null) {
                h["Content-Range"] = "bytes $s-$e/$size"
                WebResourceResponse(mime, null, 206, "Partial Content", h, stream)
            } else WebResourceResponse(mime, null, 200, "OK", h, stream)
        } catch (ex: Exception) { notFound() }
    }
}
