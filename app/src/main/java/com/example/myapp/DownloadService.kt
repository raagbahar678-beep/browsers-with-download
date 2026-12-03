package com.example.myapp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.DocumentsContract
import android.webkit.CookieManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// One download. The browser's "Downloads" screen and the notifications read these values.
class DlInfo(val id: Int, val name: String) {
    @Volatile var total: Long = -1L
    @Volatile var done: Long = 0L
    @Volatile var speed: Double = 0.0
    @Volatile var state: Int = 0 // 0 running, 1 saved, 2 failed, 3 cancelled
    @Volatile var message: String = ""
    @Volatile var cancel: Boolean = false
}

// Runs every download in the background (foreground service with a notification), so it keeps going
// when you leave the browser, lock the screen or open other apps. Works for files of any size:
// data is copied in 512 KB pieces straight to the chosen place, nothing is kept in memory.
class DownloadService : Service() {

    companion object {
        const val ACTION_START = "com.example.myapp.DL_START"
        const val ACTION_CANCEL = "com.example.myapp.DL_CANCEL"
        const val CH_PROGRESS = "dl_progress"
        const val CH_DONE = "dl_done"
        const val SUMMARY_ID = 9000

        val items = ConcurrentHashMap<Int, DlInfo>()
        private val ids = AtomicInteger(100)

        fun newId(): Int {
            return ids.incrementAndGet()
        }

        fun size(b: Long): String {
            if (b < 1024L) return "" + b + " B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var v = b.toDouble()
            var u = -1
            while (v >= 1024.0 && u < 3) {
                v /= 1024.0
                u++
            }
            return String.format(Locale.US, "%.1f %s", v, units[u])
        }

        fun speedText(bps: Double): String {
            return size(bps.toLong()) + "/s"
        }

        fun etaText(sec: Long): String {
            if (sec < 60L) return "" + sec + " s"
            if (sec < 3600L) return "" + (sec / 60L) + " min"
            return "" + (sec / 3600L) + " h " + ((sec % 3600L) / 60L) + " min"
        }

        fun line(i: DlInfo): String {
            if (i.state == 1) return "Saved - " + size(i.done)
            if (i.state == 2) return "Failed - " + i.message
            if (i.state == 3) return "Cancelled"
            val pct = if (i.total > 0L) "" + (i.done * 100L / i.total) + "% - " else ""
            val of = if (i.total > 0L) size(i.done) + " of " + size(i.total) else size(i.done)
            val sp = if (i.speed > 0.0) " - " + speedText(i.speed) else ""
            val eta = if (i.total > 0L && i.speed > 1.0) {
                " - " + etaText(((i.total - i.done) / i.speed).toLong()) + " left"
            } else {
                ""
            }
            val msg = if (i.message.isNotEmpty()) i.message + " - " else ""
            return msg + pct + of + sp + eta
        }
    }

    private class Cancelled : Exception("cancelled")
    private class Fatal(msg: String) : Exception(msg)

    private val pool = Executors.newFixedThreadPool(3)
    private val active = AtomicInteger(0)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var nm: NotificationManager
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    private val tick = object : Runnable {
        override fun run() {
            if (active.get() <= 0) return
            var running = 0
            var total = 0.0
            for (i in items.values) {
                if (i.state == 0) {
                    running++
                    total += i.speed
                    nm.notify(i.id, progressNotif(i))
                }
            }
            val text = if (total > 0.0) running.toString() + " running - " + speedText(total) else running.toString() + " running"
            nm.notify(SUMMARY_ID, buildSummary(text))
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Download progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Download finished", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (active.get() <= 0) stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_CANCEL) {
            val info = items[intent.getIntExtra("id", 0)]
            if (info != null) info.cancel = true
            if (active.get() <= 0) stopSelf()
            return START_NOT_STICKY
        }
        if (intent.action != ACTION_START) {
            if (active.get() <= 0) stopSelf()
            return START_NOT_STICKY
        }
        val id = intent.getIntExtra("id", 0)
        val name = intent.getStringExtra("name") ?: "download"
        val destStr = intent.getStringExtra("dest")
        val url = intent.getStringExtra("url")
        val ua = intent.getStringExtra("ua")
        val referer = intent.getStringExtra("referer")
        val tempPath = intent.getStringExtra("temp")

        try {
            startForeground(SUMMARY_ID, buildSummary("Starting..."), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: Exception) {
        }
        if (destStr == null) {
            if (active.get() <= 0) stopSelf()
            return START_NOT_STICKY
        }
        val dest = Uri.parse(destStr)
        val temp = if (tempPath != null) File(tempPath) else null
        val info = DlInfo(id, name)
        items[id] = info
        trimItems()
        active.incrementAndGet()
        acquireLocks()
        handler.removeCallbacks(tick)
        handler.post(tick)
        pool.execute {
            runDownload(info, dest, url, ua, referer, temp)
            handler.post { finished(info) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        releaseLocks()
        super.onDestroy()
    }

    private fun trimItems() {
        if (items.size <= 40) return
        for (i in items.values.sortedBy { it.id }) {
            if (items.size <= 30) break
            if (i.state != 0) items.remove(i.id)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wake == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "myapp:download")
                w.setReferenceCounted(false)
                w.acquire()
                wake = w
            }
        } catch (e: Exception) {
        }
        try {
            if (wifi == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "myapp:download")
                l.setReferenceCounted(false)
                l.acquire()
                wifi = l
            }
        } catch (e: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            wake?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        wake = null
        try {
            wifi?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        wifi = null
    }

    private fun openAppIntent(): PendingIntent {
        val li = packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        return PendingIntent.getActivity(this, 0, li, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildSummary(text: String): Notification {
        return Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloads")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    private fun progressNotif(i: DlInfo): Notification {
        val ci = Intent(this, DownloadService::class.java)
        ci.action = ACTION_CANCEL
        ci.putExtra("id", i.id)
        val cancel = PendingIntent.getService(this, i.id, ci, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val act = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Cancel", cancel
        ).build()
        val text = line(i)
        val b = Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(i.name)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(act)
        if (i.total > 0L) {
            b.setProgress(1000, (i.done * 1000L / i.total).toInt(), false)
        } else {
            b.setProgress(0, 0, true)
        }
        return b.build()
    }

    // Runs on the main thread when a download has ended (saved, failed or cancelled).
    private fun finished(info: DlInfo) {
        if (info.state == 3) {
            nm.cancel(info.id)
        } else {
            val ok = info.state == 1
            val n = Notification.Builder(this, CH_DONE)
                .setSmallIcon(if (ok) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
                .setContentTitle(info.name)
                .setContentText(line(info))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build()
            nm.notify(info.id, n)
        }
        if (active.decrementAndGet() <= 0) {
            handler.removeCallbacks(tick)
            releaseLocks()
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ---------------------------------------------------------------- the download itself (background thread)

    private fun runDownload(info: DlInfo, dest: Uri, url: String?, ua: String?, referer: String?, temp: File?) {
        var out: ParcelFileDescriptor.AutoCloseOutputStream? = null
        try {
            val pfd = contentResolver.openFileDescriptor(dest, "wt") ?: throw Fatal("cannot write to the chosen place")
            out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
            if (temp != null) {
                copyTemp(info, temp, out)
            } else {
                httpDownload(info, url ?: throw Fatal("no link"), ua, referer, out)
            }
            try {
                out.fd.sync()
            } catch (e: Exception) {
            }
            info.speed = 0.0
            info.state = 1
        } catch (e: Cancelled) {
            info.state = 3
        } catch (e: Throwable) {
            info.message = e.message ?: e.toString()
            info.state = 2
        } finally {
            try {
                out?.close()
            } catch (e: Exception) {
            }
            temp?.delete()
        }
        if (info.state != 1) {
            try {
                DocumentsContract.deleteDocument(contentResolver, dest)
            } catch (e: Exception) {
            }
        }
        try {
            contentResolver.releasePersistableUriPermission(
                dest, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
        }
    }

    private fun copyTemp(info: DlInfo, temp: File, out: FileOutputStream) {
        info.total = temp.length()
        val buf = ByteArray(256 * 1024)
        FileInputStream(temp).use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                info.done += n
                if (info.cancel) throw Cancelled()
            }
        }
    }

    // Downloads with automatic resume: if the connection drops, it reconnects and continues
    // from the byte where it stopped (up to 40 tries in a row).
    private fun httpDownload(info: DlInfo, startUrl: String, ua: String?, referer: String?, out: FileOutputStream) {
        val buf = ByteArray(512 * 1024)
        var attempt = 0
        while (true) {
            if (info.cancel) throw Cancelled()
            var c: HttpURLConnection? = null
            try {
                val conn = connect(startUrl, ua, referer, info.done)
                c = conn
                val code = conn.responseCode
                if (info.done > 0L && code == 200) {
                    // the server ignored the resume request: start the file again from the beginning
                    try {
                        out.channel.truncate(0L)
                        out.channel.position(0L)
                    } catch (e: Exception) {
                        throw Fatal("the server cannot resume and the place cannot be rewound")
                    }
                    info.done = 0L
                }
                if (code == 206) {
                    val cr = conn.getHeaderField("Content-Range")
                    val slash = if (cr != null) cr.lastIndexOf('/') else -1
                    if (cr != null && slash >= 0) {
                        val t = cr.substring(slash + 1).trim().toLongOrNull()
                        if (t != null) info.total = t
                    }
                } else {
                    val cl = conn.contentLengthLong
                    info.total = if (cl > 0L) cl else -1L
                }
                info.message = ""
                var lastT = System.nanoTime()
                var lastB = info.done
                val ins = conn.inputStream
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    try {
                        out.write(buf, 0, n)
                    } catch (e: IOException) {
                        throw Fatal("could not write the file (disk full?): " + (e.message ?: ""))
                    }
                    info.done += n
                    attempt = 0
                    val now = System.nanoTime()
                    if (now - lastT >= 1000000000L) {
                        val inst = (info.done - lastB) * 1.0e9 / (now - lastT)
                        info.speed = if (info.speed <= 0.0) inst else info.speed * 0.6 + inst * 0.4
                        lastT = now
                        lastB = info.done
                    }
                    if (info.cancel) throw Cancelled()
                }
                if (info.total > 0L && info.done < info.total) throw IOException("connection closed early")
                return
            } catch (e: Cancelled) {
                throw e
            } catch (e: Fatal) {
                throw e
            } catch (e: IOException) {
                attempt++
                if (attempt > 40) throw Fatal("network problem: " + (e.message ?: ""))
                info.speed = 0.0
                info.message = "Reconnecting (" + attempt + ")"
                waitSeconds(info, minOf(30, 2 * attempt))
            } finally {
                try {
                    c?.disconnect()
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun waitSeconds(info: DlInfo, s: Int) {
        var k = 0
        while (k < s * 10) {
            if (info.cancel) throw Cancelled()
            Thread.sleep(100)
            k++
        }
    }

    private fun connect(startUrl: String, ua: String?, referer: String?, from: Long): HttpURLConnection {
        var u = startUrl
        var hops = 0
        while (true) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20000
            c.readTimeout = 60000
            if (!ua.isNullOrBlank()) c.setRequestProperty("User-Agent", ua)
            val ck = CookieManager.getInstance().getCookie(u)
            if (!ck.isNullOrBlank()) c.setRequestProperty("Cookie", ck)
            if (!referer.isNullOrBlank()) c.setRequestProperty("Referer", referer)
            c.setRequestProperty("Accept-Encoding", "identity")
            if (from > 0L) c.setRequestProperty("Range", "bytes=" + from + "-")
            val code = c.responseCode
            if (code in 300..399 && code != 304 && hops < 8) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc == null) throw Fatal("bad redirect")
                u = URL(URL(u), loc).toString()
                hops++
                continue
            }
            if (code == 408 || code == 429 || code >= 500) {
                c.disconnect()
                throw IOException("server answered " + code)
            }
            if (code >= 400) {
                c.disconnect()
                throw Fatal("server answered " + code)
            }
            return c
        }
    }
}
