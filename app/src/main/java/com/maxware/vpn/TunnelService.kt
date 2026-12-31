package com.maxware.vpn

import android.app.*
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TunnelService : VpnService() {
    companion object {
        const val STOP = "stop"
        @Volatile var state = "off"
        @Volatile var mode = "vpn"
        @Volatile var since = 0L
        @Volatile var listener: ((String, String?) -> Unit)? = null
        @Volatile private var core: CoreController? = null

        private val lines = ArrayDeque<String>()

        fun log(text: String) = synchronized(lines) {
            lines.addLast(SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + text)
            while (lines.size > 300) lines.removeFirst()
        }

        fun logs(dir: File): String {
            val app = synchronized(lines) { lines.joinToString("\n") }
            val xray = try { File(dir, "core.log").readLines().takeLast(100).joinToString("\n") } catch (_: Exception) { "" }
            return if (xray.isBlank()) app else "$app\n\n--- Xray ---\n$xray"
        }

        fun clearLogs(dir: File) {
            synchronized(lines) { lines.clear() }
            try { File(dir, "core.log").writeText("") } catch (_: Exception) {}
        }

        /** bytes (down, up) moved since the previous call */
        @Synchronized fun drain(): Pair<Long, Long> {
            var down = 0L
            var up = 0L
            core?.queryAllOutboundTrafficStats()?.split(';')?.forEach {
                val p = it.split(',')
                if (p.size == 3 && p[0] == "proxy") {
                    val n = p[2].toLongOrNull() ?: 0L
                    if (p[1] == "downlink") down += n else up += n
                }
            }
            return down to up
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private var tun: ParcelFileDescriptor? = null
    // every connect or disconnect makes the older attempt stale
    private val generation = AtomicInteger()

    private val callback = object : CoreCallbackHandler {
        override fun startup(): Long = 0
        override fun shutdown(): Long = 0
        override fun onEmitStatus(p0: Long, p1: String?): Long {
            if (!p1.isNullOrBlank()) log(p1)
            return 0
        }
    }

    private fun report(s: String, message: String? = null) {
        state = s
        listener?.invoke(s, message)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == STOP) {
            generation.incrementAndGet()
            val seconds = if (since > 0) (System.currentTimeMillis() - since) / 1000 else 0
            log(if (seconds > 0) "Disconnected after ${seconds / 60}m ${seconds % 60}s" else "Disconnected")
            since = 0
            worker.execute { close(null) }
            return START_NOT_STICKY
        }
        notifyRunning()
        val config = intent.getStringExtra("config")
        val dns = intent.getStringExtra("dns").orEmpty().split(',').filter { it.isNotBlank() }
        val id = generation.incrementAndGet()
        val started = System.currentTimeMillis()
        mode = if (config == null) "dns" else "vpn"
        since = 0
        if (config == null) log("Connecting to DNS")
        report("connecting")
        worker.execute {
            if (id != generation.get()) return@execute
            // kill switch: nothing leaves outside the VPN while the server is being checked
            if (config == null) release() else try {
                open(null, emptyList(), block = true)
                log("Internet blocked until connected")
            } catch (e: Exception) {
                log("Error: ${e.message}")
                close("اتصال ناموفق بود: ${e.message}")
                return@execute
            }
            thread { if (config == null) { spin(started); worker.execute { finish(id, null, dns) } } else check(id, config, dns, started) }
        }
        return START_NOT_STICKY
    }

    /** stays in "connecting" until the server answers, the user cancels, or five attempts fail */
    private fun check(id: Int, config: String, dns: List<String>, started: Long) {
        if (config.startsWith("!")) {
            log("Invalid config: " + config.drop(1))
            worker.execute { if (id == generation.get()) close("کانفیگ نامعتبر است") }
            return
        }
        var count = 0
        var last = ""
        while (id == generation.get()) {
            count++
            var reason = "server did not reply"
            val ms = try {
                Libv2ray.measureOutboundDelay(config, "https://www.gstatic.com/generate_204")
            } catch (e: Exception) {
                reason = e.message ?: reason
                -1L
            }
            if (id != generation.get()) return
            if (ms >= 0) {
                log("Server replied: $ms ms")
                spin(started)
                worker.execute { finish(id, config, dns) }
                return
            }
            // the last part of a core error says what is wrong; repeat it only now and then
            val short = reason.substringAfterLast(" > ").take(200)
            if (short != last || count % 10 == 0) log("Attempt $count failed: $short")
            last = short
            // don't spin forever on a dead server
            if (count >= 5) {
                worker.execute { if (id == generation.get()) close("سرور جواب نداد؛ سرور دیگری را امتحان کنید") }
                return
            }
            try { Thread.sleep(3000) } catch (_: InterruptedException) { return }
        }
    }

    /** keeps the button spinning for at least 3 seconds */
    private fun spin(started: Long) {
        val left = 3000 - (System.currentTimeMillis() - started)
        if (left > 0) Thread.sleep(left)
    }

    private fun finish(id: Int, config: String?, dns: List<String>) {
        if (id != generation.get()) return
        try {
            open(config, dns)
            since = System.currentTimeMillis()
            log("Connected")
            report("connected")
        } catch (e: Exception) {
            log("Error: ${e.message}")
            close("اتصال ناموفق بود: ${e.message}")
        }
    }

    /** a new interface replaces the old one, so the old one is closed only afterwards: no gap */
    private fun open(config: String?, dns: List<String>, block: Boolean = false) {
        try { core?.stopLoop() } catch (_: Exception) {}
        core = null
        val old = tun
        val builder = Builder().setSession("Max").setMtu(1500).addAddress("10.10.14.1", 30)
        dns.ifEmpty { listOf("1.1.1.1") }.forEach { builder.addDnsServer(it) }
        if (config != null || block) {
            builder.addRoute("0.0.0.0", 0).addAddress("fd00:10:14::1", 126).addRoute("::", 0)
            // the core runs inside this app, so its own sockets must stay outside the tunnel
            builder.addDisallowedApplication(packageName)
        }
        val fd = builder.establish() ?: error("مجوز VPN داده نشده")
        tun = fd
        try { old?.close() } catch (_: Exception) {}
        if (config != null) {
            val controller = Libv2ray.newCoreController(callback)
            val file = File(filesDir, "core.log")
            file.writeText("")
            val json = JSONObject(config)
            json.put("log", JSONObject().put("loglevel", "warning").put("error", file.absolutePath))
            controller.startLoop(json.toString(), fd.fd)
            core = controller
        }
    }

    private fun release() {
        try { core?.stopLoop() } catch (_: Exception) {}
        core = null
        try { tun?.close() } catch (_: Exception) {}
        tun = null
    }

    private fun close(message: String?) {
        release()
        since = 0
        report("off", message)
        @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun notifyRunning() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW))
        }
        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "vpn") else Notification.Builder(this)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, TunnelService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        builder.setSmallIcon(R.drawable.icon).setContentTitle("Max").setContentText("VPN فعال است")
            .setContentIntent(open).addAction(0, "قطع اتصال", stop).setOngoing(true)
        startForeground(1, builder.build())
    }

    override fun onRevoke() {
        generation.incrementAndGet()
        log("VPN permission revoked")
        worker.execute { close(null) }
    }

    override fun onDestroy() {
        generation.incrementAndGet()
        worker.execute { release() }
        worker.shutdown()
        super.onDestroy()
    }
}
