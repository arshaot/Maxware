package com.maxware.vpn

import android.app.AlertDialog
import android.graphics.Bitmap
import android.widget.ImageView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.View
import android.webkit.*
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.integration.android.IntentIntegrator
import libv2ray.Libv2ray
import org.json.JSONObject
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.concurrent.thread

private const val VPN = 1
private const val IMPORT = 2
private const val BACKUP = 3
private const val RESTORE = 4
private const val QR_IMAGE = 5

class MainActivity : Activity() {
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }

    // real networks only: the request leaves out our own VPN, which stays up when the internet drops
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        private val up = mutableSetOf<Network>()
        override fun onAvailable(network: Network) { up.add(network) }
        override fun onLost(network: Network) {
            up.remove(network)
            if (up.isEmpty()) runOnUiThread { js("onNet", false) }
        }
    }

    private fun isOnline() = connectivity.allNetworks.any {
        val caps = connectivity.getNetworkCapabilities(it)
        caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private val pings = Executors.newFixedThreadPool(8)
    private var pending: Intent? = null
    private var backupText = ""

    private val ticker = object : Runnable {
        override fun run() {
            if (TunnelService.state == "connected" && TunnelService.mode == "vpn") {
                val (down, up) = TunnelService.drain()
                js("onStats", down, up)
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        go.Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.blockNetworkLoads = true
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            // only the bundled page may run here, because it can reach the bridge
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun onPageFinished(view: WebView, url: String) = sync()
        }
        web.addJavascriptInterface(Bridge(), "Android")
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), netCallback)
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 0)
    }

    override fun onResume() {
        super.onResume()
        TunnelService.listener = { _, message -> sync(message) }
        sync()
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        connectivity.unregisterNetworkCallback(netCallback)
        TunnelService.listener = null
        web.destroy()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        js("onSystemTheme")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("!!(window.onBack&&window.onBack())") { if (it != "true") finish() }
    }

    private fun sync(message: String? = null) =
        js("onSync", TunnelService.state, message ?: "", TunnelService.since, TunnelService.mode)

    private fun js(name: String, vararg args: Any) {
        val list = args.joinToString(",") { if (it is String) JSONObject.quote(it) else it.toString() }
        runOnUiThread { web.evaluateJavascript("window.$name&&window.$name($list)", null) }
    }

    private fun start(config: String?, dns: String) {
        pending = Intent(this, TunnelService::class.java).putExtra("config", config).putExtra("dns", dns)
        val permission = VpnService.prepare(this)
        if (permission == null) launch() else startActivityForResult(permission, VPN)
    }

    private fun launch() {
        val intent = pending ?: return
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    private fun pick(code: Int, type: String) =
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type), code)

    private fun read(uri: Uri) = limited(contentResolver.openInputStream(uri)!!)

    // a huge file or subscription must not exhaust memory
    private fun limited(input: InputStream): String = input.bufferedReader().use {
        val text = StringBuilder()
        val buffer = CharArray(8192)
        while (true) {
            val count = it.read(buffer)
            if (count < 0) break
            text.append(buffer, 0, count)
            require(text.length <= 8_000_000)
        }
        text.toString()
    }

    private fun decodeQr(uri: Uri): String {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, size) }
        val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, maxOf(size.outWidth, size.outHeight) / 1200) }
        val image = contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, options) }!!
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val source = RGBLuminanceSource(image.width, image.height, pixels)
        return MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scan != null) {
            scan.contents?.let { js("onImport", it) }
            return
        }
        if (requestCode == VPN) {
            if (resultCode == RESULT_OK) launch() else js("onSync", "off", "مجوز VPN داده نشد", 0L, "vpn")
            return
        }
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            when (requestCode) {
                IMPORT -> js("onImport", read(uri))
                RESTORE -> js("onRestore", read(uri))
                QR_IMAGE -> js("onImport", decodeQr(uri))
                BACKUP -> {
                    contentResolver.openOutputStream(uri)!!.use { it.write(backupText.toByteArray()) }
                    js("say", "پشتیبان ذخیره شد")
                }
            }
        } catch (e: Exception) {
            js("say", "خواندن یا نوشتن فایل ناموفق بود")
        }
    }

    inner class Bridge {
        private val prefs get() = getSharedPreferences("app", MODE_PRIVATE)

        @JavascriptInterface fun load(): String = prefs.getString("data", "{}")!!
        @JavascriptInterface fun save(json: String) { prefs.edit().putString("data", json).apply() }
        @JavascriptInterface fun connect(config: String, dns: String) = runOnUiThread { start(config, dns) }
        @JavascriptInterface fun connectDns(dns: String) = runOnUiThread { start(null, dns) }
        @JavascriptInterface fun disconnect() = runOnUiThread {
            startService(Intent(this@MainActivity, TunnelService::class.java).setAction(TunnelService.STOP))
        }

        @JavascriptInterface fun ping(id: String, config: String) {
            pings.execute {
                val ms = try {
                    Libv2ray.measureOutboundDelay(config, "https://www.gstatic.com/generate_204")
                } catch (e: Exception) { -1L }
                TunnelService.log(if (ms < 0) "Ping timed out" else "Ping: $ms ms")
                js("onPing", id, ms)
            }
        }

        @JavascriptInterface fun fetchSub(url: String) {
            thread {
                var text = ""
                for (address in mirrors(url)) {
                    try {
                        require(address.startsWith("https://", true) || address.startsWith("http://", true))
                        val c = URL(address).openConnection() as HttpURLConnection
                        c.connectTimeout = 15000
                        c.readTimeout = 30000
                        c.setRequestProperty("User-Agent", "v2rayNG/1.10")
                        require(c.responseCode == 200)
                        text = limited(c.inputStream)
                        if (text.isNotBlank()) break
                    } catch (e: Exception) {
                        TunnelService.log("Sub failed (${Uri.parse(address).host}): ${e.javaClass.simpleName}")
                    }
                }
                js("onSub", text, url)
            }
        }

        // GitHub is often unreachable without a VPN, so the same file is also tried through jsDelivr
        private fun mirrors(url: String): List<String> {
            val m = Regex("^https?://(?:raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/(?:refs/heads/)?([^/]+)|github\\.com/([^/]+)/([^/]+)/(?:blob|raw)/(?:refs/heads/)?([^/]+))/(.+)$")
                .find(url) ?: return listOf(url)
            val g = m.groupValues
            val (user, repo, branch) = if (g[1].isNotEmpty()) Triple(g[1], g[2], g[3]) else Triple(g[4], g[5], g[6])
            val path = g[7].substringBefore('?')
            return listOf(
                "https://raw.githubusercontent.com/$user/$repo/$branch/$path",
                "https://cdn.jsdelivr.net/gh/$user/$repo@$branch/$path",
                "https://fastly.jsdelivr.net/gh/$user/$repo@$branch/$path"
            )
        }

        @JavascriptInterface fun bars(top: String, bottom: String) = runOnUiThread {
            val statusColor = android.graphics.Color.parseColor(top)
            val navColor = android.graphics.Color.parseColor(bottom)
            window.statusBarColor = statusColor
            // API 24 and 25 cannot draw dark navigation icons, so the bar stays dark there
            if (Build.VERSION.SDK_INT >= 26) window.navigationBarColor = navColor
            var flags = 0
            if (android.graphics.Color.luminance(statusColor) > 0.5f) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (Build.VERSION.SDK_INT >= 26 && android.graphics.Color.luminance(navColor) > 0.5f) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        }

        @JavascriptInterface fun showQr(text: String) = runOnUiThread {
            try {
                val size = 640
                val bits = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
                val pixels = IntArray(size * size) {
                    if (bits.get(it % size, it / size)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                }
                val image = ImageView(this@MainActivity)
                image.setImageBitmap(Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888))
                image.adjustViewBounds = true
                AlertDialog.Builder(this@MainActivity).setView(image).setPositiveButton(android.R.string.ok, null).show()
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "ساخت کد QR ممکن نشد", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface fun note(text: String) = TunnelService.log(text)

        @JavascriptInterface fun logs(): String = TunnelService.logs(filesDir)
        @JavascriptInterface fun clearLogs() = TunnelService.clearLogs(filesDir)

        @JavascriptInterface fun online(): Boolean = isOnline()

        // a connected Wi-Fi can still have no internet, so really ask a few sites.
        // this app stays outside its own VPN, so this tests the line itself
        @JavascriptInterface fun checkNet() {
            thread {
                val result = when {
                    reaches("https://www.gstatic.com/generate_204") ||
                        reaches("https://cp.cloudflare.com/generate_204") -> "ok"
                    reaches("https://www.aparat.com") -> "local"
                    else -> "none"
                }
                TunnelService.log("Internet check: $result")
                runOnUiThread { js("onNetCheck", result) }
            }
        }

        private fun reaches(address: String): Boolean = try {
            val c = URL(address).openConnection() as HttpURLConnection
            c.connectTimeout = 5000
            c.readTimeout = 5000
            c.requestMethod = "HEAD"
            val answered = c.responseCode in 200..499
            c.disconnect()
            answered
        } catch (e: Exception) { false }

        @JavascriptInterface fun systemDark(): Boolean =
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

        // Android 12+ takes its accent color from the wallpaper
        @JavascriptInterface fun phoneColor(): String =
            if (Build.VERSION.SDK_INT >= 31) "#%06x".format(0xFFFFFF and getColor(android.R.color.system_accent1_500)) else ""

        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            val clip = ClipData.newPlainText("config", text)
            // configs hold passwords: keep them out of the clipboard preview
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        }

        @JavascriptInterface fun paste() = runOnUiThread {
            val text = getSystemService(ClipboardManager::class.java).primaryClip
                ?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
            if (text.isNullOrBlank()) js("say", "کلیپ‌بورد خالی است") else js("onImport", text)
        }

        @JavascriptInterface fun share(text: String) = runOnUiThread {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
        }

        @JavascriptInterface fun scanQr() = runOnUiThread {
            IntentIntegrator(this@MainActivity).setBeepEnabled(false).initiateScan()
        }

        @JavascriptInterface fun qrFromImage() = runOnUiThread { pick(QR_IMAGE, "image/*") }
        @JavascriptInterface fun importFile() = runOnUiThread { pick(IMPORT, "*/*") }
        @JavascriptInterface fun restore() = runOnUiThread { pick(RESTORE, "*/*") }

        @JavascriptInterface fun backup(json: String) = runOnUiThread {
            backupText = json
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/json").putExtra(Intent.EXTRA_TITLE, "max-backup.json"), BACKUP
            )
        }
    }
}
