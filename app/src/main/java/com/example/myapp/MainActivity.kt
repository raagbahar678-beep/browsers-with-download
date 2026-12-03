package com.example.myapp

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap

class Entry(val title: String, val url: String)

class Pic(val uri: Uri, val name: String, val mime: String)

class Tab(val web: WebView) {
    var title: String = ""
    var url: String = ""
    var pending: String? = null
}

class MainActivity : Activity() {

    companion object {
        const val HOME = "https://www.google.com"
        const val REQ_FILE = 1001
        const val REQ_FOLDER = 1002
        const val REQ_TXT = 1003
        const val REQ_SAVE_DL = 1004
        const val MATCH = -1
        const val WRAP = -2
    }

    private val tabs = ArrayList<Tab>()
    private var cur = -1
    private val bookmarks = ArrayList<Entry>()
    private val history = ArrayList<Entry>()
    private var desktop = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null

    private lateinit var prefs: SharedPreferences
    private lateinit var root: LinearLayout
    private lateinit var content: FrameLayout
    private lateinit var urlBar: EditText
    private lateinit var progress: ProgressBar
    private lateinit var backBtn: Button
    private lateinit var fwdBtn: Button
    private lateinit var reloadBtn: Button
    private lateinit var homeBtn: Button
    private lateinit var tabsBtn: Button
    private lateinit var menuBtn: Button
    private lateinit var goBtn: Button
    private lateinit var autoBtn: Button

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var apRunning = false
    @Volatile private var apCancel = false
    private var apDialogRefresh: (() -> Unit)? = null

    private val chromeMajor: String by lazy {
        val m = Regex("Chrome/([0-9]+)").find(WebSettings.getDefaultUserAgent(this))
        if (m != null) m.groupValues[1] + ".0.0.0" else "124.0.0.0"
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("browser", Context.MODE_PRIVATE)
        desktop = prefs.getBoolean("desktop", false)
        loadEntries("bookmarks", bookmarks)
        loadEntries("history", history)
        buildUi()
        setContentView(root)
        restoreTabs()
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        saveSession()
        CookieManager.getInstance().flush()
        // NOTE: we deliberately do NOT call web.onPause() here. It freezes JavaScript and
        // network streaming, which breaks Claude's streaming replies and causes retries.
    }

    override fun onResume() {
        super.onResume()
        curTab()?.web?.onResume()
    }

    override fun onDestroy() {
        super.onDestroy()
        apCancel = true
        for (t in tabs) {
            t.web.stopLoading()
            t.web.destroy()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustom()
            return
        }
        val t = curTab()
        if (t != null && t.web.canGoBack()) {
            t.web.goBack()
            return
        }
        if (tabs.size > 1) {
            closeTab(cur)
            return
        }
        super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        handleApResult(requestCode, resultCode, data)
        handleDlResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            val cb = fileCallback
            fileCallback = null
            if (cb != null) {
                cb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            }
        }
    }

    // ---------------------------------------------------------------- keyboard + mouse

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && customView == null) {
            if (handleKey(event)) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_SCROLL && (ev.metaState and KeyEvent.META_CTRL_ON) != 0) {
            val w = curTab()?.web
            if (w != null) {
                if (ev.getAxisValue(MotionEvent.AXIS_VSCROLL) > 0f) w.zoomIn() else w.zoomOut()
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun handleKey(e: KeyEvent): Boolean {
        val code = e.keyCode
        val ctrl = e.isCtrlPressed
        val alt = e.isAltPressed
        val w = curTab()?.web
        if (ctrl) {
            when (code) {
                KeyEvent.KEYCODE_L -> { focusUrl(); return true }
                KeyEvent.KEYCODE_T -> { addTab(HOME, true); return true }
                KeyEvent.KEYCODE_W -> { closeTab(cur); return true }
                KeyEvent.KEYCODE_R -> { w?.reload(); return true }
                KeyEvent.KEYCODE_D -> { addBookmark(); return true }
                KeyEvent.KEYCODE_B -> { showEntries("Bookmarks", bookmarks, true); return true }
                KeyEvent.KEYCODE_H -> { showEntries("History", history, false); return true }
                KeyEvent.KEYCODE_J -> { openDownloads(); return true }
                KeyEvent.KEYCODE_TAB -> { nextTab(if (e.isShiftPressed) -1 else 1); return true }
                KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD -> { w?.zoomIn(); return true }
                KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> { w?.zoomOut(); return true }
                else -> { }
            }
        }
        if (alt) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { goBack(); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { goForward(); return true }
                KeyEvent.KEYCODE_HOME -> { goHome(); return true }
                else -> { }
            }
        }
        when (code) {
            KeyEvent.KEYCODE_F5 -> { w?.reload(); return true }
            KeyEvent.KEYCODE_F6 -> { focusUrl(); return true }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (urlBar.hasFocus()) {
                    val t = curTab()
                    if (t != null) urlBar.setText(t.web.url ?: t.url)
                    hideKeyboard()
                    w?.requestFocus()
                } else {
                    w?.stopLoading()
                }
                return true
            }
            else -> { }
        }
        return false
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int): Int {
        return (v * resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun btn(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.setAllCaps(false)
        b.textSize = 12f
        b.isFocusable = false
        b.isFocusableInTouchMode = false
        b.minWidth = 0
        b.minimumWidth = 0
        b.minHeight = dp(44)
        b.minimumHeight = dp(44)
        b.setPadding(dp(2), 0, dp(2), 0)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun buildUi() {
        root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.WHITE)

        backBtn = btn("Back") { goBack() }
        fwdBtn = btn("Fwd") { goForward() }
        reloadBtn = btn("Reload") { reloadOrStop() }
        homeBtn = btn("Home") { goHome() }
        tabsBtn = btn("Tabs 1") { showTabs() }
        menuBtn = btn("Menu") { showMenu() }
        autoBtn = btn("Auto") { showAuto() }

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        val all = listOf(backBtn, fwdBtn, reloadBtn, homeBtn, tabsBtn, autoBtn, menuBtn)
        for (b in all) {
            bar.addView(b, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))

        urlBar = EditText(this)
        urlBar.setSingleLine(true)
        urlBar.textSize = 15f
        urlBar.hint = "Search Google or type a URL"
        urlBar.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        urlBar.imeOptions = EditorInfo.IME_ACTION_GO
        urlBar.setSelectAllOnFocus(true)
        urlBar.setOnEditorActionListener { _, actionId, event ->
            val enter = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                go(urlBar.text.toString())
                true
            } else {
                false
            }
        }
        goBtn = btn("Go") { go(urlBar.text.toString()) }

        val addr = LinearLayout(this)
        addr.orientation = LinearLayout.HORIZONTAL
        addr.setPadding(dp(4), 0, dp(4), 0)
        addr.addView(urlBar, LinearLayout.LayoutParams(0, WRAP, 1f))
        addr.addView(goBtn, LinearLayout.LayoutParams(dp(56), WRAP))
        root.addView(addr, LinearLayout.LayoutParams(MATCH, WRAP))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.visibility = View.INVISIBLE
        root.addView(progress, LinearLayout.LayoutParams(MATCH, dp(3)))

        content = FrameLayout(this)
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    private fun focusUrl() {
        urlBar.requestFocus()
        urlBar.selectAll()
    }

    private fun updateTabsBtn() {
        tabsBtn.text = "Tabs " + tabs.size
    }

    // ---------------------------------------------------------------- navigation

    private fun resolve(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return HOME
        val low = s.lowercase()
        if (low.startsWith("http://") || low.startsWith("https://") || low.startsWith("about:")) return s
        if (!s.contains(" ") && (s.contains(".") || low.startsWith("localhost"))) return "https://" + s
        return "https://www.google.com/search?q=" + URLEncoder.encode(s, "UTF-8")
    }

    private fun go(raw: String) {
        val w = curTab()?.web ?: return
        w.loadUrl(resolve(raw))
        hideKeyboard()
        w.requestFocus()
    }

    private fun goBack() {
        val w = curTab()?.web ?: return
        if (w.canGoBack()) w.goBack()
    }

    private fun goForward() {
        val w = curTab()?.web ?: return
        if (w.canGoForward()) w.goForward()
    }

    private fun goHome() {
        val w = curTab()?.web ?: return
        w.loadUrl(HOME)
    }

    private fun reloadOrStop() {
        val w = curTab()?.web ?: return
        if (reloadBtn.text.toString() == "Stop") {
            w.stopLoading()
            reloadBtn.text = "Reload"
            progress.visibility = View.INVISIBLE
        } else {
            w.reload()
        }
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        if (i.getBooleanExtra("ap_run", false)) {
            i.removeExtra("ap_run")
            val uris = i.getStringArrayListExtra("ap_uris") ?: ArrayList<String>()
            val names = i.getStringArrayListExtra("ap_names") ?: ArrayList<String>()
            val mimes = i.getStringArrayListExtra("ap_mimes") ?: ArrayList<String>()
            val q = ArrayList<Pic>()
            for (k in 0 until uris.size) {
                if (k < names.size && k < mimes.size) q.add(Pic(Uri.parse(uris[k]), names[k], mimes[k]))
            }
            val tx = i.getStringExtra("ap_txt")
            if (tx != null) q.add(Pic(Uri.parse(tx), i.getStringExtra("ap_txtname") ?: "prompt.txt", "text/plain"))
            if (q.isNotEmpty()) {
                remoteRun(q, i.getIntExtra("ap_gap", 5), i.getBooleanExtra("ap_autosend", true))
            }
            return
        }
        if (i.action == Intent.ACTION_VIEW) {
            val d = i.data
            if (d != null) addTab(d.toString(), true)
        }
    }

    private fun openExternal(u: String) {
        try {
            val i: Intent = if (u.startsWith("intent:")) {
                Intent.parseUri(u, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(u))
            }
            i.addCategory(Intent.CATEGORY_BROWSABLE)
            i.component = null
            i.selector = null
            startActivity(i)
        } catch (e: Exception) {
            toast("No app can open this link")
        }
    }

    // ---------------------------------------------------------------- tabs

    private fun curTab(): Tab? {
        return if (cur >= 0 && cur < tabs.size) tabs[cur] else null
    }

    private fun isCur(t: Tab): Boolean {
        return cur >= 0 && cur < tabs.size && tabs[cur] === t
    }

    private fun uaString(): String {
        return if (desktop) {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chromeMajor + " Safari/537.36"
        } else {
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + chromeMajor + " Mobile Safari/537.36"
        }
    }

    private fun addTab(url: String?, select: Boolean): Tab {
        val w = WebView(this)
        val tab = Tab(w)
        setupWebView(w, tab)
        tabs.add(tab)
        if (url != null) {
            tab.url = url
            w.loadUrl(url)
        }
        if (select) selectTab(tabs.size - 1) else updateTabsBtn()
        return tab
    }

    private fun selectTab(i: Int) {
        if (i < 0 || i >= tabs.size) return
        cur = i
        val t = tabs[i]
        content.removeAllViews()
        (t.web.parent as? ViewGroup)?.removeView(t.web)
        content.addView(t.web, FrameLayout.LayoutParams(MATCH, MATCH))
        t.web.onResume()
        val p = t.pending
        if (p != null) {
            t.pending = null
            t.web.loadUrl(p)
        }
        urlBar.setText(t.web.url ?: t.url)
        progress.visibility = View.INVISIBLE
        reloadBtn.text = "Reload"
        updateTabsBtn()
        t.web.requestFocus()
    }

    private fun recoverTab(dead: WebView) {
        val idx = tabs.indexOfFirst { it.web === dead }
        if (idx < 0) return
        val old = tabs[idx]
        val u = if (old.url.startsWith("http")) old.url else HOME
        val nt = Tab(WebView(this))
        setupWebView(nt.web, nt)
        nt.url = u
        nt.title = u
        nt.pending = u
        tabs[idx] = nt
        content.removeView(old.web)
        old.web.destroy()
        if (idx == cur) selectTab(idx)
        toast("Page crashed, reloading")
    }

    private fun closeTab(i: Int) {
        if (i < 0 || i >= tabs.size) return
        val t = tabs.removeAt(i)
        content.removeView(t.web)
        t.web.stopLoading()
        t.web.destroy()
        if (tabs.isEmpty()) {
            cur = -1
            addTab(HOME, true)
            return
        }
        if (i < cur) {
            cur -= 1
            updateTabsBtn()
        } else if (i == cur) {
            cur = -1
            selectTab(minOf(i, tabs.size - 1))
        } else {
            updateTabsBtn()
        }
    }

    private fun nextTab(d: Int) {
        val n = tabs.size
        if (n < 2) return
        selectTab(((cur + d) % n + n) % n)
    }

    private fun showTabs() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(8), dp(8), dp(8), dp(8))
        val sv = ScrollView(this)
        sv.addView(box)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Tabs (" + tabs.size + ")")
            .setPositiveButton("New tab") { _, _ -> addTab(HOME, true) }
            .setNegativeButton("Close", null)
            .create()

        for (i in 0 until tabs.size) {
            val t = tabs[i]
            val shown = t.web.title
            var label = if (!shown.isNullOrEmpty()) shown else if (t.title.isNotEmpty()) t.title else t.url
            if (label.isEmpty()) label = "New tab"
            if (label.length > 45) label = label.substring(0, 45)
            if (i == cur) label = "* " + label

            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL

            val tv = TextView(this)
            tv.text = label
            tv.textSize = 15f
            tv.setPadding(dp(8), dp(12), dp(8), dp(12))
            tv.setOnClickListener {
                dlg.dismiss()
                selectTab(i)
            }
            row.addView(tv, LinearLayout.LayoutParams(0, WRAP, 1f))

            val x = Button(this)
            x.text = "X"
            x.setOnClickListener {
                dlg.dismiss()
                closeTab(i)
                showTabs()
            }
            row.addView(x, LinearLayout.LayoutParams(dp(56), WRAP))
            box.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        dlg.setView(sv)
        dlg.show()
    }

    // ---------------------------------------------------------------- WebView

    private fun setupWebView(w: WebView, tab: Tab) {
        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.allowFileAccess = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        s.userAgentString = uaString()

        // WebView normally adds an "X-Requested-With: <package name>" header to every request,
        // which Chrome never sends. Remove it so claude.ai treats this like normal Chrome.
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
            }
        } catch (e: Throwable) {
        }

        // Keep the page's renderer at high priority even when the app is in the background,
        // so a streaming Claude reply is less likely to be killed by Android.
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, true)

        w.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: return false
                if (u.startsWith("http://") || u.startsWith("https://") || u.startsWith("about:") ||
                    u.startsWith("data:") || u.startsWith("blob:") || u.startsWith("javascript:")) {
                    return false
                }
                openExternal(u)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (url == null) return
                view?.evaluateJavascript(hookJs, null)
                tab.url = url
                if (isCur(tab) && !urlBar.hasFocus()) urlBar.setText(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                if (url == null || url == "about:blank") return
                tab.url = url
                if (isCur(tab) && !urlBar.hasFocus()) urlBar.setText(url)
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                val dead = view ?: return false
                if (tabs.none { it.web === dead }) return false
                content.post { recoverTab(dead) }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                CookieManager.getInstance().flush()
                view?.evaluateJavascript(hookJs, null)
                val u = url ?: return
                tab.url = u
                val t = view?.title ?: u
                tab.title = if (t.isEmpty()) u else t
                addHistory(tab.title, u)
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (!isCur(tab)) return
                progress.progress = newProgress
                if (newProgress >= 100) {
                    progress.visibility = View.INVISIBLE
                    reloadBtn.text = "Reload"
                } else {
                    progress.visibility = View.VISIBLE
                    reloadBtn.text = "Stop"
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (title != null) tab.title = title
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val nt = addTab(null, true)
                transport.webView = nt.web
                msg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                content.post {
                    val idx = tabs.indexOfFirst { it.web === window }
                    if (idx >= 0) closeTab(idx)
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                val intent: Intent = try {
                    fileChooserParams?.createIntent() ?: fallbackPicker()
                } catch (e: Exception) {
                    fallbackPicker()
                }
                try {
                    startActivityForResult(intent, REQ_FILE)
                } catch (e: Exception) {
                    fileCallback = null
                    filePathCallback?.onReceiveValue(null)
                    return false
                }
                return true
            }

            override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                showCustom(view, callback)
            }

            override fun onHideCustomView() {
                hideCustom()
            }
        }

        w.addJavascriptInterface(DlBridge(), "AndroidDL")
        w.setDownloadListener(DownloadListener { url, ua, cd, mime, _ ->
            startDownload(w, url, ua, cd, mime)
        })
    }

    private fun fallbackPicker(): Intent {
        val i = Intent(Intent.ACTION_GET_CONTENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        return i
    }

    @Suppress("DEPRECATION")
    private fun showCustom(v: View, cb: WebChromeClient.CustomViewCallback?) {
        customView = v
        customCb = cb
        val decor = window.decorView as FrameLayout
        decor.addView(v, FrameLayout.LayoutParams(MATCH, MATCH))
        root.visibility = View.GONE
        decor.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    @Suppress("DEPRECATION")
    private fun hideCustom() {
        val v = customView ?: return
        val decor = window.decorView as FrameLayout
        decor.removeView(v)
        customView = null
        root.visibility = View.VISIBLE
        decor.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        customCb?.onCustomViewHidden()
        customCb = null
    }

    // ---------------------------------------------------------------- downloads
    // Every download opens the phone's "Save as" screen: you choose the folder and the file name.
    // Works for normal links, blob: links (Claude artifacts / exports) and data: links.

    private class DlItem(
        val name: String,
        val mime: String,
        val url: String?,
        val ua: String?,
        val referer: String?,
        val temp: File?
    )

    private class BlobJob(val out: FileOutputStream, val temp: File, var name: String, var mime: String)

    private val dlQueue = ArrayList<DlItem>()
    private var dlCurrent: DlItem? = null
    private val blobJobs = ConcurrentHashMap<String, BlobJob>()

    // Injected into every page: remembers blobs for 2 minutes (so a site that deletes its
    // download link right after the click cannot break the download) and remembers file names.
    private val hookJs: String = """
(function(){
 if(window.__dlHook)return; window.__dlHook=true;
 var blobs={}, names={};
 window.__blobs=blobs; window.__dlnames=names;
 try{
  var oc=URL.createObjectURL.bind(URL);
  URL.createObjectURL=function(o){var u=oc(o);try{if(o instanceof Blob)blobs[u]=o;}catch(e){}return u;};
  var orv=URL.revokeObjectURL.bind(URL);
  URL.revokeObjectURL=function(u){setTimeout(function(){try{delete blobs[u];orv(u);}catch(e){}},120000);};
 }catch(e){}
 try{
  var oa=HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click=function(){try{if(this.download&&this.href)names[this.href]=this.download;}catch(e){}return oa.apply(this,arguments);};
  document.addEventListener('click',function(e){try{var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;if(a&&a.href)names[a.href]=a.download;}catch(x){}},true);
 }catch(e){}
})();
""".trimIndent()

    private fun blobCaptureJs(url: String, token: String): String {
        return "(function(u,t){" +
            "function fail(m){AndroidDL.fail(t,String(m));}" +
            "function go(b){" +
            "try{AndroidDL.meta(t,(window.__dlnames&&window.__dlnames[u])||'',b.type||'');}catch(e){}" +
            "var CH=196608,pos=0;" +
            "function next(){" +
            "if(pos>=b.size){AndroidDL.done(t);return;}" +
            "var r=new FileReader();" +
            "r.onload=function(){var s=r.result;AndroidDL.chunk(t,s.substring(s.indexOf(',')+1));pos+=CH;next();};" +
            "r.onerror=function(){fail('read error');};" +
            "r.readAsDataURL(b.slice(pos,pos+CH));}" +
            "next();}" +
            "try{var b=window.__blobs&&window.__blobs[u];" +
            "if(b){go(b);}else{fetch(u).then(function(r){return r.blob();}).then(go).catch(fail);}" +
            "}catch(e){fail(e);}" +
            "})(" + JSONObject.quote(url) + "," + JSONObject.quote(token) + ");"
    }

    inner class DlBridge {
        @JavascriptInterface
        fun meta(token: String, name: String, mime: String) {
            val j = blobJobs[token] ?: return
            if (name.isNotBlank()) j.name = name
            if (mime.isNotBlank()) j.mime = mime
        }

        @JavascriptInterface
        fun chunk(token: String, b64: String) {
            val j = blobJobs[token] ?: return
            try {
                j.out.write(Base64.decode(b64, Base64.DEFAULT))
            } catch (e: Exception) {
                finishBlob(token, e.message ?: "write error")
            }
        }

        @JavascriptInterface
        fun done(token: String) {
            finishBlob(token, null)
        }

        @JavascriptInterface
        fun fail(token: String, msg: String) {
            finishBlob(token, msg)
        }
    }

    private fun finishBlob(token: String, err: String?) {
        val j = blobJobs.remove(token) ?: return
        try {
            j.out.close()
        } catch (e: Exception) {
        }
        if (err != null) {
            j.temp.delete()
            ui.post { toast("Download failed: " + err) }
            return
        }
        val name = niceName(j.name, j.mime)
        ui.post { queueSave(DlItem(name, j.mime, null, null, null, j.temp)) }
    }

    private fun niceName(hint: String?, mime: String?): String {
        var n = (hint ?: "").trim()
        n = n.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (n.isEmpty()) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime ?: "")
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            n = "download_" + stamp + "." + (ext ?: "bin")
        }
        return n
    }

    private fun fixMime(name: String, mime: String): String {
        val dot = name.lastIndexOf('.')
        if (dot >= 0 && dot < name.length - 1) {
            val m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).lowercase())
            if (m != null) return m
        }
        return if (mime.isBlank()) "application/octet-stream" else mime
    }

    private fun startDownload(w: WebView, url: String, ua: String?, cd: String?, mime: String?) {
        try {
            if (url.startsWith("blob:")) {
                val token = UUID.randomUUID().toString()
                val temp = File(cacheDir, "dl_" + token + ".tmp")
                blobJobs[token] = BlobJob(FileOutputStream(temp), temp, "", mime ?: "")
                toast("Preparing download...")
                w.evaluateJavascript(blobCaptureJs(url, token), null)
            } else if (url.startsWith("data:")) {
                toast("Preparing download...")
                Thread {
                    try {
                        val comma = url.indexOf(',')
                        if (comma < 0) throw Exception("bad data link")
                        val meta = url.substring(5, comma)
                        val payload = url.substring(comma + 1)
                        val bytes = if (meta.endsWith(";base64")) {
                            Base64.decode(payload, Base64.DEFAULT)
                        } else {
                            Uri.decode(payload).toByteArray(Charsets.UTF_8)
                        }
                        val m = if (!mime.isNullOrBlank()) mime else meta.substringBefore(';')
                        val temp = File(cacheDir, "dl_" + UUID.randomUUID().toString() + ".tmp")
                        FileOutputStream(temp).use { it.write(bytes) }
                        val name = niceName(null, m)
                        ui.post { queueSave(DlItem(name, m, null, null, null, temp)) }
                    } catch (e: Exception) {
                        ui.post { toast("Download failed: " + (e.message ?: "")) }
                    }
                }.start()
            } else if (url.startsWith("http://") || url.startsWith("https://")) {
                val name = niceName(URLUtil.guessFileName(url, cd, mime), mime)
                queueSave(DlItem(name, mime ?: "", url, ua, w.url, null))
            } else {
                toast("This download type is not supported")
            }
        } catch (e: Exception) {
            toast("Download failed: " + (e.message ?: ""))
        }
    }

    private fun queueSave(item: DlItem) {
        dlQueue.add(item)
        pumpDownloads()
    }

    // Shows the "Save as" screen for the next waiting download (one at a time).
    private fun pumpDownloads() {
        if (dlCurrent != null || dlQueue.isEmpty()) return
        val item = dlQueue.removeAt(0)
        dlCurrent = item
        try {
            val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = fixMime(item.name, item.mime)
            i.putExtra(Intent.EXTRA_TITLE, item.name)
            startActivityForResult(i, REQ_SAVE_DL)
        } catch (e: Exception) {
            dlCurrent = null
            item.temp?.delete()
            toast("Cannot open the save screen")
            pumpDownloads()
        }
    }

    private fun handleDlResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_SAVE_DL) return
        val item = dlCurrent
        dlCurrent = null
        if (item == null) return
        val dest = data?.data
        if (resultCode != RESULT_OK || dest == null) {
            item.temp?.delete()
            toast("Download cancelled")
            pumpDownloads()
            return
        }
        try {
            contentResolver.takePersistableUriPermission(
                dest, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: Exception) {
        }
        askNotifPermission()
        // The download runs inside DownloadService: it keeps going when you leave this app,
        // shows the speed in a notification, and has no size limit.
        val si = Intent(this, DownloadService::class.java)
        si.action = DownloadService.ACTION_START
        si.putExtra("id", DownloadService.newId())
        si.putExtra("name", item.name)
        si.putExtra("dest", dest.toString())
        si.putExtra("url", item.url)
        si.putExtra("ua", item.ua)
        si.putExtra("referer", item.referer)
        si.putExtra("temp", item.temp?.absolutePath)
        try {
            startForegroundService(si)
            toast("Downloading " + item.name + " (speed shown in the notification)")
        } catch (e: Exception) {
            item.temp?.delete()
            toast("Cannot start the download: " + (e.message ?: ""))
        }
        pumpDownloads()
    }

    private fun askNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notif", false)) {
            prefs.edit().putBoolean("asked_notif", true).apply()
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
            }
        }
    }

    // Live list of downloads: percent, size, speed and time left. Refreshes every second.
    private fun openDownloads() {
        val tv = TextView(this)
        tv.textSize = 14f
        tv.setPadding(dp(16), dp(12), dp(16), dp(12))
        val sv = ScrollView(this)
        sv.addView(tv)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Downloads")
            .setView(sv)
            .setPositiveButton("Close", null)
            .setNeutralButton("Stop all") { _, _ ->
                for (d in DownloadService.items.values) {
                    if (d.state == 0) d.cancel = true
                }
            }
            .create()
        val refresh = object : Runnable {
            override fun run() {
                val list = DownloadService.items.values.sortedByDescending { it.id }
                tv.text = if (list.isEmpty()) {
                    "No downloads yet."
                } else {
                    list.joinToString("\n\n") { it.name + "\n" + DownloadService.line(it) }
                }
                if (dlg.isShowing) ui.postDelayed(this, 1000)
            }
        }
        dlg.show()
        refresh.run()
    }

    // ---------------------------------------------------------------- menu, bookmarks, history

    private fun showMenu() {
        val items = arrayOf(
            "New tab",
            "Bookmarks",
            "Add bookmark",
            "History",
            if (desktop) "Desktop site: ON (tap to switch off)" else "Desktop site: OFF (tap to switch on)",
            "Downloads",
            "Share page link",
            "Clear cookies, logins and history",
            "Close this tab",
            "Auto paste images + txt"
        )
        val b = AlertDialog.Builder(this)
        b.setItems(items) { _, which ->
            when (which) {
                0 -> { addTab(HOME, true) }
                1 -> { showEntries("Bookmarks", bookmarks, true) }
                2 -> { addBookmark() }
                3 -> { showEntries("History", history, false) }
                4 -> { toggleDesktop() }
                5 -> { openDownloads() }
                6 -> { shareLink() }
                7 -> { confirmClear() }
                8 -> { closeTab(cur) }
                9 -> { showAuto() }
                else -> { }
            }
        }
        b.setNegativeButton("Close", null)
        b.show()
    }

    private fun toggleDesktop() {
        desktop = !desktop
        prefs.edit().putBoolean("desktop", desktop).apply()
        for (t in tabs) {
            t.web.settings.userAgentString = uaString()
        }
        curTab()?.web?.reload()
        toast(if (desktop) "Desktop site on" else "Mobile site on")
    }

    private fun shareLink() {
        val t = curTab() ?: return
        val u = t.web.url ?: t.url
        if (u.isEmpty()) return
        val i = Intent(Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_TEXT, u)
        startActivity(Intent.createChooser(i, "Share link"))
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("Clear data?")
            .setMessage("This signs you out of all sites and clears history.")
            .setPositiveButton("Clear") { _, _ -> clearData() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        curTab()?.web?.clearCache(true)
        history.clear()
        saveEntries("history", history)
        toast("Cleared")
    }

    private fun addBookmark() {
        val t = curTab() ?: return
        val u = t.web.url ?: t.url
        if (!u.startsWith("http")) {
            toast("Nothing to bookmark")
            return
        }
        for (e in bookmarks) {
            if (e.url == u) {
                toast("Already bookmarked")
                return
            }
        }
        val title = if (t.title.isEmpty()) u else t.title
        bookmarks.add(0, Entry(title, u))
        saveEntries("bookmarks", bookmarks)
        toast("Bookmark added")
    }

    private fun addHistory(title: String, url: String) {
        if (!url.startsWith("http")) return
        if (history.isNotEmpty() && history[0].url == url) return
        history.add(0, Entry(title, url))
        while (history.size > 500) {
            history.removeAt(history.size - 1)
        }
    }

    private fun showEntries(title: String, list: ArrayList<Entry>, isBookmarks: Boolean) {
        if (list.isEmpty()) {
            toast("Nothing here yet")
            return
        }
        val key = if (isBookmarks) "bookmarks" else "history"
        val labels = Array(list.size) { i -> list[i].title + "\n" + list[i].url }
        val b = AlertDialog.Builder(this)
        b.setTitle(title + (if (isBookmarks) " (long-press to delete)" else " (long-press = new tab)"))
        b.setItems(labels) { d, which ->
            d.dismiss()
            val e = list[which]
            curTab()?.web?.loadUrl(e.url)
        }
        b.setNegativeButton("Close", null)
        b.setNeutralButton("Clear all") { _, _ ->
            list.clear()
            saveEntries(key, list)
        }
        val dlg = b.create()
        dlg.show()
        dlg.listView.setOnItemLongClickListener { _, _, pos, _ ->
            if (pos >= 0 && pos < list.size) {
                if (isBookmarks) {
                    list.removeAt(pos)
                    saveEntries(key, list)
                    dlg.dismiss()
                    showEntries(title, list, isBookmarks)
                } else {
                    val e = list[pos]
                    dlg.dismiss()
                    addTab(e.url, true)
                }
            }
            true
        }
    }

    // ---------------------------------------------------------------- auto paste

    private val imgExt = setOf("png", "jpg", "jpeg", "webp", "gif")

    // Helper injected into the Claude page. Files arrive in base64 pieces, are rebuilt
    // into a File, and are pasted into the chat box exactly like Ctrl+V of a file.
    private val apJs = """
(function () {
  window.__ap = {
    parts: [], name: "file", mime: "application/octet-stream",
    begin: function (n, m) { this.parts = []; this.name = n; this.mime = m; },
    add: function (s) { this.parts.push(s); },
    paste: function () {
      var arrs = [];
      for (var i = 0; i < this.parts.length; i++) {
        var b = atob(this.parts[i]);
        var u = new Uint8Array(b.length);
        for (var j = 0; j < b.length; j++) { u[j] = b.charCodeAt(j); }
        arrs.push(u);
      }
      this.parts = [];
      var file = new File(arrs, this.name, { type: this.mime });
      var dt = new DataTransfer();
      dt.items.add(file);
      var el = document.querySelector('div.ProseMirror[contenteditable="true"]') ||
               document.querySelector('[contenteditable="true"]') ||
               document.querySelector('textarea');
      if (el) {
        el.focus();
        var ev = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
        el.dispatchEvent(ev);
        return 'paste';
      }
      var inp = document.querySelector('input[type=file]');
      if (inp) {
        inp.files = dt.files;
        inp.dispatchEvent(new Event('change', { bubbles: true }));
        return 'input';
      }
      return 'none';
    },
    send: function () {
      var sels = ['button[aria-label="Send message"]', 'button[aria-label="Send Message"]',
                  'button[data-testid="send-button"]', 'button[aria-label*="Send"]'];
      var b = null;
      for (var i = 0; i < sels.length && !b; i++) { b = document.querySelector(sels[i]); }
      if (b) {
        if (b.disabled || b.getAttribute('aria-disabled') === 'true') { return 'wait'; }
        b.click();
        return 'sent';
      }
      return 'wait';
    },
    enter: function () {
      var el = document.querySelector('div.ProseMirror[contenteditable="true"]') ||
               document.querySelector('[contenteditable="true"]');
      if (!el) { return 'none'; }
      el.focus();
      var o = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
      el.dispatchEvent(new KeyboardEvent('keydown', o));
      el.dispatchEvent(new KeyboardEvent('keypress', o));
      el.dispatchEvent(new KeyboardEvent('keyup', o));
      return 'enter';
    }
  };
})();
"""

    private fun assignText(): String {
        return prefs.getString("ap_assign", null) ?: BuildConfig.ASSIGN
    }

    private fun gapSeconds(): Int {
        val g = prefs.getInt("ap_gap", 5)
        return if (g < 1) 1 else g
    }

    private fun browserGapSeconds(): Int {
        val g = prefs.getInt("ap_bgap", 10)
        return if (g < 0) 0 else g
    }

    private fun autoSendOn(): Boolean {
        return prefs.getBoolean("ap_autosend", true)
    }

    private fun sleepMs(ms: Long) {
        var t = 0L
        while (t < ms && !apCancel) {
            Thread.sleep(100)
            t += 100
        }
    }

    private fun jsCall(w: WebView, code: String): String {
        val q = java.util.concurrent.LinkedBlockingQueue<String>()
        ui.post { w.evaluateJavascript(code) { r -> q.offer(r ?: "") } }
        return q.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: ""
    }

    // Worker thread: waits for the attachments, then presses Claude's Send button.
    private fun sendNow(w: WebView) {
        sleepMs(2000)
        var sent = false
        for (i in 0 until 40) {
            if (apCancel) return
            val r = jsCall(w, "window.__ap.send();")
            if (r.contains("sent")) {
                sent = true
                break
            }
            sleepMs(1000)
        }
        if (!sent && !apCancel) {
            val r = jsCall(w, "window.__ap.enter();")
            sent = r.contains("enter")
        }
        ui.post { toast(if (sent) "Sent" else "Could not press Send") }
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

    private fun folderLabel(s: String): String {
        return try {
            Uri.decode(DocumentsContract.getTreeDocumentId(Uri.parse(s)))
        } catch (e: Exception) {
            "chosen"
        }
    }

    // Finds files named 1.png / 2.jpg / 3.jpeg ... in the chosen folder: number -> file
    private fun scanFolder(tree: Uri): HashMap<Int, Pic> {
        val out = HashMap<Int, Pic>()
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
                if (!imgExt.contains(ext)) continue
                val num = base.toIntOrNull() ?: continue
                if (out.containsKey(num)) continue
                val mime = when (ext) {
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "webp" -> "image/webp"
                    else -> "image/gif"
                }
                out[num] = Pic(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime)
            }
        }
        return out
    }

    private fun handleApResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val u = data?.data ?: return
        if (requestCode == REQ_FOLDER) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
            }
            prefs.edit().putString("ap_folder", u.toString()).apply()
            apDialogRefresh?.invoke()
        } else if (requestCode == REQ_TXT) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
            }
            prefs.edit().putString("ap_txt", u.toString()).apply()
            apDialogRefresh?.invoke()
        }
    }

    private fun showAuto() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(8), dp(16), dp(8))
        val sv = ScrollView(this)
        sv.addView(box)

        val info = TextView(this)
        info.textSize = 13f
        box.addView(info, LinearLayout.LayoutParams(MATCH, WRAP))

        val l1 = TextView(this)
        l1.text = "Images for this browser (e.g. 1 2 3 4  or  4 5 9 10  or  1-4). Empty = built-in default:"
        l1.textSize = 12f
        l1.setPadding(0, dp(10), 0, 0)
        box.addView(l1, LinearLayout.LayoutParams(MATCH, WRAP))

        val assignBox = EditText(this)
        assignBox.setText(prefs.getString("ap_assign", null) ?: "")
        assignBox.hint = if (BuildConfig.ASSIGN.isEmpty()) "no built-in default" else BuildConfig.ASSIGN
        assignBox.inputType = InputType.TYPE_CLASS_TEXT
        box.addView(assignBox, LinearLayout.LayoutParams(MATCH, WRAP))

        val l2 = TextView(this)
        l2.text = "Seconds between each paste:"
        l2.textSize = 12f
        l2.setPadding(0, dp(6), 0, 0)
        box.addView(l2, LinearLayout.LayoutParams(MATCH, WRAP))

        val gapBox = EditText(this)
        gapBox.setText(gapSeconds().toString())
        gapBox.inputType = InputType.TYPE_CLASS_NUMBER
        box.addView(gapBox, LinearLayout.LayoutParams(MATCH, WRAP))

        val l3 = TextView(this)
        l3.text = "Seconds between browsers (browser N starts (N-1) x this after START):"
        l3.textSize = 12f
        l3.setPadding(0, dp(6), 0, 0)
        box.addView(l3, LinearLayout.LayoutParams(MATCH, WRAP))

        val bgapBox = EditText(this)
        bgapBox.setText(browserGapSeconds().toString())
        bgapBox.inputType = InputType.TYPE_CLASS_NUMBER
        box.addView(bgapBox, LinearLayout.LayoutParams(MATCH, WRAP))

        val sendChk = CheckBox(this)
        sendChk.text = "Press Send automatically after pasting"
        sendChk.isChecked = autoSendOn()
        box.addView(sendChk, LinearLayout.LayoutParams(MATCH, WRAP))

        val saveInputs = {
            val t = assignBox.text.toString().trim()
            val ed = prefs.edit()
            if (t.isEmpty()) ed.remove("ap_assign") else ed.putString("ap_assign", t)
            val g = gapBox.text.toString().trim().toIntOrNull() ?: 5
            ed.putInt("ap_gap", if (g < 1) 1 else g)
            val bg = bgapBox.text.toString().trim().toIntOrNull() ?: 10
            ed.putInt("ap_bgap", if (bg < 0) 0 else bg)
            ed.putBoolean("ap_autosend", sendChk.isChecked)
            ed.apply()
        }

        val refresh: () -> Unit = {
            val f = prefs.getString("ap_folder", null)
            val t = prefs.getString("ap_txt", null)
            val sb = StringBuilder()
            sb.append("Browser ").append(BuildConfig.COPY_ID).append("\n")
            sb.append("Image folder: ").append(if (f == null) "NOT CHOSEN" else folderLabel(f)).append("\n")
            sb.append("Txt file: ").append(if (t == null) "none" else (queryName(Uri.parse(t)) ?: "chosen")).append("\n")
            sb.append(if (apRunning) "Status: RUNNING" else "Status: idle")
            info.text = sb.toString()
        }
        refresh()
        apDialogRefresh = refresh

        val dlg = AlertDialog.Builder(this)
            .setTitle("Auto paste to Claude")
            .setView(sv)
            .setNegativeButton("Close", null)
            .create()
        dlg.setOnDismissListener {
            saveInputs()
            apDialogRefresh = null
        }

        box.addView(btn("Choose image folder") {
            saveInputs()
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            try {
                startActivityForResult(i, REQ_FOLDER)
            } catch (e: Exception) {
                toast("No folder picker available")
            }
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        box.addView(btn("Choose txt file (same for all images)") {
            saveInputs()
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            i.addCategory(Intent.CATEGORY_OPENABLE)
            i.type = "*/*"
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            try {
                startActivityForResult(i, REQ_TXT)
            } catch (e: Exception) {
                toast("No file picker available")
            }
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        box.addView(btn("Remove txt file") {
            prefs.edit().remove("ap_txt").apply()
            refresh()
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        box.addView(btn("START auto paste (open the Claude chat first)") {
            saveInputs()
            dlg.dismiss()
            startAuto()
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        box.addView(btn("STOP") {
            apCancel = true
            toast("Stopping")
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        dlg.show()
    }

    private fun startAuto() {
        if (apRunning) {
            toast("Already running")
            return
        }
        val w = curTab()?.web
        if (w == null) return
        val host = try {
            Uri.parse(w.url ?: "").host ?: ""
        } catch (e: Exception) {
            ""
        }
        if (!host.endsWith("claude.ai")) {
            toast("Open the Claude chat page first")
            return
        }
        val folderStr = prefs.getString("ap_folder", null)
        if (folderStr == null) {
            toast("Choose the image folder first")
            return
        }
        val nums = parseNums(assignText())
        if (nums.isEmpty()) {
            toast("No image numbers set for this browser")
            return
        }
        val turn = (BuildConfig.COPY_ID.toIntOrNull() ?: 1) - 1
        val startWait = (if (turn < 0) 0 else turn) * browserGapSeconds() * 1000L
        runAuto(w, folderStr, prefs.getString("ap_txt", null), nums, gapSeconds(), autoSendOn(), startWait, false, null)
    }

    // Called when the Controller app opens this browser.
    private fun remoteRun(queue: ArrayList<Pic>, gap: Int, autoSend: Boolean) {
        if (apRunning) {
            toast("Already running")
            return
        }
        val w = curTab()?.web
        if (w == null) return
        runAuto(w, null, null, ArrayList<Int>(), gap, autoSend, 0L, true, queue)
    }

    private fun runAuto(
        w: WebView, folderStr: String?, txtStr: String?, nums: List<Int>,
        gap: Int, autoSend: Boolean, startWait: Long, loadClaude: Boolean, preset: ArrayList<Pic>?
    ) {
        apRunning = true
        apCancel = false
        toast(if (startWait > 0) "Auto paste armed" else "Auto paste started")
        if (loadClaude) w.loadUrl("https://claude.ai/new")

        Thread {
            try {
                var ready = true
                if (loadClaude) {
                    sleepMs(4000)
                    ready = false
                    for (k in 0 until 60) {
                        if (apCancel) break
                        val r = jsCall(w, "document.querySelector('div.ProseMirror[contenteditable=\"true\"]') ? 'yes' : 'no';")
                        if (r.contains("yes")) {
                            ready = true
                            break
                        }
                        sleepMs(1000)
                    }
                    if (!ready) ui.post { toast("Claude chat did not load (logged in?)") }
                }
                if (ready && startWait > 0) {
                    ui.post { toast("Waiting " + (startWait / 1000) + "s for this browser's turn") }
                    sleepMs(startWait)
                }
                if (ready) {
                    val queue = ArrayList<Pic>()
                    if (preset != null) {
                        queue.addAll(preset)
                    } else if (folderStr != null) {
                        val found = scanFolder(Uri.parse(folderStr))
                        val missing = ArrayList<Int>()
                        for (n in nums) {
                            val p = found[n]
                            if (p != null) queue.add(p) else missing.add(n)
                        }
                        if (txtStr != null) {
                            val u = Uri.parse(txtStr)
                            queue.add(Pic(u, queryName(u) ?: "prompt.txt", "text/plain"))
                        }
                        if (missing.isNotEmpty()) {
                            ui.post { toast("Not found in folder: " + missing.joinToString(" ")) }
                        }
                    }
                    if (queue.isEmpty()) {
                        ui.post { toast("Nothing to paste") }
                    } else {
                        ui.post { w.evaluateJavascript(apJs, null) }
                        for (i in 0 until queue.size) {
                            if (apCancel) break
                            if (i > 0) sleepMs(gap * 1000L)
                            if (apCancel) break
                            pushOne(w, queue[i], i + 1, queue.size)
                        }
                        if (!apCancel && autoSend) sendNow(w)
                        ui.post { toast(if (apCancel) "Stopped" else "Finished") }
                    }
                }
            } catch (e: Exception) {
                ui.post { toast("Auto paste error: " + e.message) }
            } finally {
                apRunning = false
                ui.post { apDialogRefresh?.invoke() }
            }
        }.start()
    }

    // Runs on the worker thread: sends one file to the page in base64 pieces, then pastes it.
    private fun pushOne(w: WebView, p: Pic, idx: Int, total: Int) {
        val nameJs = JSONObject.quote(p.name)
        val mimeJs = JSONObject.quote(p.mime)
        ui.post { w.evaluateJavascript("window.__ap.begin(" + nameJs + "," + mimeJs + ");", null) }
        val buf = ByteArray(196608)
        contentResolver.openInputStream(p.uri).use { ins ->
            if (ins == null) throw Exception("cannot open " + p.name)
            while (true) {
                var n = 0
                while (n < buf.size) {
                    val r = ins.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
                if (n <= 0) break
                val s = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                ui.post { w.evaluateJavascript("window.__ap.add('" + s + "');", null) }
                if (n < buf.size) break
            }
        }
        ui.post {
            w.evaluateJavascript("window.__ap.paste();") { r ->
                if (r != null && (r.contains("paste") || r.contains("input"))) {
                    toast("Pasted " + idx + "/" + total + ": " + p.name)
                } else {
                    toast("Could not find the chat box for " + p.name)
                }
            }
        }
    }

    // ---------------------------------------------------------------- persistence

    private fun loadEntries(key: String, list: ArrayList<Entry>) {
        list.clear()
        try {
            val s = prefs.getString(key, "[]") ?: "[]"
            val a = JSONArray(s)
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                list.add(Entry(o.getString("t"), o.getString("u")))
            }
        } catch (e: Exception) {
        }
    }

    private fun saveEntries(key: String, list: ArrayList<Entry>) {
        val a = JSONArray()
        for (e in list) {
            val o = JSONObject()
            o.put("t", e.title)
            o.put("u", e.url)
            a.put(o)
        }
        prefs.edit().putString(key, a.toString()).apply()
    }

    private fun saveSession() {
        val a = JSONArray()
        for (t in tabs) {
            val p = t.pending
            val u: String = if (p != null) p else (t.web.url ?: t.url)
            if (u.isNotEmpty()) a.put(u)
        }
        prefs.edit()
            .putString("tabs", a.toString())
            .putInt("cur", cur)
            .putBoolean("desktop", desktop)
            .apply()
        saveEntries("history", history)
        saveEntries("bookmarks", bookmarks)
    }

    private fun restoreTabs() {
        var any = false
        try {
            val s = prefs.getString("tabs", "[]") ?: "[]"
            val a = JSONArray(s)
            for (i in 0 until a.length()) {
                val u = a.getString(i)
                val t = addTab(null, false)
                t.url = u
                t.title = u
                t.pending = u
                any = true
            }
        } catch (e: Exception) {
        }
        if (!any || tabs.isEmpty()) {
            addTab(HOME, true)
            return
        }
        var c = prefs.getInt("cur", 0)
        if (c < 0 || c >= tabs.size) c = 0
        selectTab(c)
    }
}
