package com.example.controller

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

class Pic(val uri: Uri, val name: String, val mime: String)

class RunService : Service() {

    private val h = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var overlay: TextView? = null
    private var failed = 0

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val ids = intent.getIntArrayExtra("ids") ?: IntArray(0)
        val nums = intent.getStringArrayListExtra("nums") ?: ArrayList<String>()
        val gap = intent.getIntExtra("gap", 10)
        val pgap = intent.getIntExtra("pgap", 5)
        val send = intent.getBooleanExtra("autosend", true)
        val folder = intent.getStringExtra("folder")
        val txt = intent.getStringExtra("txt")
        if (ids.isEmpty() || folder == null || nums.size != ids.size) {
            stopSelf()
            return START_NOT_STICKY
        }

        startFg()
        showOverlay()
        h.removeCallbacksAndMessages(null)
        failed = 0

        // The Controller reads the folder itself, then gives each browser only its own files.
        val found = HashMap<Int, Pic>()
        try {
            scanFolder(Uri.parse(folder), found)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot read the image folder: " + e.message, Toast.LENGTH_LONG).show()
        }
        var txtName = "prompt.txt"
        if (txt != null) txtName = queryName(Uri.parse(txt)) ?: "prompt.txt"

        for (k in ids.indices) {
            h.postDelayed({
                setStatus("Opening browser " + ids[k] + "  (" + (k + 1) + "/" + ids.size + ")   tap here = STOP")
                launch(ids[k], nums[k], pgap, send, found, txt, txtName)
            }, k * gap * 1000L)
        }
        h.postDelayed({
            setStatus("All opened" + (if (failed > 0) " (" + failed + " not installed)" else ""))
            h.postDelayed({ stopSelf() }, 8000L)
        }, (ids.size - 1) * gap * 1000L + 3000L)
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ctl", "Controller", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "ctl")
            .setContentTitle("Controller is opening browsers")
            .setContentText("Tap the box on screen to stop")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    // A small box on screen. It also lets this app open other apps from the background
    // and keeps the screen on while the run is going.
    private fun showOverlay() {
        if (overlay != null) return
        val w = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(this)
        tv.setBackgroundColor(Color.argb(220, 20, 20, 20))
        tv.setTextColor(Color.WHITE)
        tv.textSize = 12f
        tv.setPadding(24, 16, 24, 16)
        tv.text = "Controller starting..."
        tv.setOnClickListener { stopSelf() }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.BOTTOM or Gravity.END
        try {
            w.addView(tv, lp)
            overlay = tv
            wm = w
        } catch (e: Exception) {
        }
    }

    private fun setStatus(s: String) {
        overlay?.text = s
    }

    private fun parseNums(s: String): List<Int> {
        val out = ArrayList<Int>()
        for (tok in s.split(Regex("[\\s,;]+"))) {
            if (tok.isEmpty()) continue
            val d = tok.indexOf('-')
            if (d > 0) {
                val a = tok.substring(0, d).toIntOrNull()
                val b = tok.substring(d + 1).toIntOrNull()
                if (a != null && b != null && a <= b && b - a < 1000) {
                    for (k in a..b) {
                        if (!out.contains(k)) out.add(k)
                    }
                }
            } else {
                val k = tok.toIntOrNull()
                if (k != null && !out.contains(k)) out.add(k)
            }
        }
        return out
    }

    private fun queryName(u: Uri): String? {
        return try {
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    // Finds files named 1.png / 2.jpg / 101.jpeg ... in the chosen folder: number -> file
    private fun scanFolder(tree: Uri, out: HashMap<Int, Pic>) {
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val kids = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        contentResolver.query(kids, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val name = c.getString(1) ?: continue
                val dot = name.lastIndexOf('.')
                if (dot <= 0) continue
                val base = name.substring(0, dot).trim()
                val ext = name.substring(dot + 1).trim().lowercase()
                val mime = when (ext) {
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    else -> ""
                }
                if (mime.isEmpty()) continue
                val num = base.toIntOrNull() ?: continue
                if (out.containsKey(num)) continue
                out[num] = Pic(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime)
            }
        }
    }

    private fun launch(
        id: Int, nums: String, pgap: Int, send: Boolean,
        found: HashMap<Int, Pic>, txt: String?, txtName: String
    ) {
        val uris = ArrayList<String>()
        val names = ArrayList<String>()
        val mimes = ArrayList<String>()
        val missing = ArrayList<Int>()
        for (n in parseNums(nums)) {
            val p = found[n]
            if (p != null) {
                uris.add(p.uri.toString())
                names.add(p.name)
                mimes.add(p.mime)
            } else {
                missing.add(n)
            }
        }
        if (missing.isNotEmpty()) {
            Toast.makeText(this, "Browser " + id + ": images not found: " + missing.joinToString(" "), Toast.LENGTH_LONG).show()
        }
        if (uris.isEmpty() && txt == null) {
            setStatus("Browser " + id + ": nothing to paste, skipped")
            return
        }

        val i = Intent()
        i.component = ComponentName("com.example.myapp.c" + id, "com.example.myapp.MainActivity")
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.putExtra("ap_run", true)
        i.putStringArrayListExtra("ap_uris", uris)
        i.putStringArrayListExtra("ap_names", names)
        i.putStringArrayListExtra("ap_mimes", mimes)
        i.putExtra("ap_gap", pgap)
        i.putExtra("ap_autosend", send)
        if (txt != null) {
            i.putExtra("ap_txt", txt)
            i.putExtra("ap_txtname", txtName)
        }
        val all = ArrayList<Uri>()
        for (u in uris) all.add(Uri.parse(u))
        if (txt != null) all.add(Uri.parse(txt))
        val clip = ClipData.newRawUri("ap", all[0])
        for (k in 1 until all.size) clip.addItem(ClipData.Item(all[k]))
        i.clipData = clip
        try {
            startActivity(i)
        } catch (e: Exception) {
            failed++
            setStatus("Browser " + id + " is not installed")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        h.removeCallbacksAndMessages(null)
        try {
            val o = overlay
            if (o != null) wm?.removeView(o)
        } catch (e: Exception) {
        }
        overlay = null
        stopForeground(true)
    }
}
