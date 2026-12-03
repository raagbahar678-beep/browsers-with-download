package com.example.controller

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Shows a floating SAVE button on top of the numbered browser apps.
// Tap it -> type the txt file name -> Save. All Claude replies on the page are written to that file.
class ScreenReaderService : AccessibilityService() {

    companion object {
        const val BROWSER_PREFIX = "com.example.myapp."
    }

    private class Line(
        val text: String,
        val label: Boolean,
        val top: Int,
        val bottom: Int,
        val cls: String,
        val clickable: Boolean
    )

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private var wm: WindowManager? = null
    private var button: TextView? = null
    private var panel: View? = null
    @Volatile private var busy = false
    @Volatile private var captureThread: Thread? = null
    @Volatile private var captured: ArrayList<Line>? = null
    @Volatile private var captureError: String? = null
    private val uiWords = setOf("copy", "copied", "retry", "edit", "share", "download", "regenerate")

    private fun dp(v: Int): Int {
        return (v * resources.displayMetrics.density + 0.5f).toInt()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = getSharedPreferences("controller", MODE_PRIVATE)
        addButton()
        updateVisibility()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val t = event.eventType
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            updateVisibility()
        }
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        try {
            val p = panel
            if (p != null) wm?.removeView(p)
        } catch (e: Exception) {
        }
        panel = null
        try {
            val b = button
            if (b != null) wm?.removeView(b)
        } catch (e: Exception) {
        }
        button = null
        super.onDestroy()
    }

    private fun toast(s: String) {
        handler.post { Toast.makeText(this, s, Toast.LENGTH_LONG).show() }
    }

    private fun addButton() {
        val w = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = w
        val b = TextView(this)
        b.text = "SAVE"
        b.setTextColor(Color.WHITE)
        b.setBackgroundColor(0xDD1565C0.toInt())
        b.textSize = 14f
        b.gravity = Gravity.CENTER
        b.setPadding(dp(14), dp(10), dp(14), dp(10))
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = dp(8)
        lp.y = dp(220)
        var sx = 0
        var sy = 0
        var dx = 0f
        var dy = 0f
        var moved = false
        b.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = lp.x
                    sy = lp.y
                    dx = e.rawX
                    dy = e.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val mx = (e.rawX - dx).toInt()
                    val my = (e.rawY - dy).toInt()
                    if (Math.abs(mx) > dp(6) || Math.abs(my) > dp(6)) moved = true
                    if (moved) {
                        lp.x = sx + mx
                        lp.y = sy + my
                        try {
                            w.updateViewLayout(b, lp)
                        } catch (ex: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) capture()
                    true
                }
                else -> false
            }
        }
        b.visibility = View.GONE
        w.addView(b, lp)
        button = b
    }

    // The button is only shown while one of the numbered browser apps is on screen.
    private fun updateVisibility() {
        val pkg = try {
            rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }
        if (pkg == null) return
        val b = button ?: return
        val want = if (pkg.startsWith(BROWSER_PREFIX)) View.VISIBLE else View.GONE
        if (b.visibility != want) b.visibility = want
    }

    // Tap on SAVE: start reading the page right now (in the background), and ask for the file name.
    private fun capture() {
        if (busy || panel != null) return
        val root = rootInActiveWindow
        if (root == null) {
            toast("Cannot read the screen, try again")
            return
        }
        busy = true
        captured = null
        captureError = null
        val th = Thread {
            try {
                captured = collect(root)
            } catch (e: Throwable) {
                captureError = e.message ?: e.toString()
            }
        }
        captureThread = th
        th.start()
        showPanel()
    }

    private fun showPanel() {
        val w = wm
        if (w == null) {
            busy = false
            return
        }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setBackgroundColor(Color.WHITE)
        box.setPadding(dp(16), dp(14), dp(16), dp(14))

        val title = TextView(this)
        title.text = "Save all Claude replies to a txt file"
        title.setTextColor(Color.BLACK)
        title.textSize = 16f
        box.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val et = EditText(this)
        et.setSingleLine(true)
        et.hint = "txt file name"
        et.setTextColor(Color.BLACK)
        et.setHintTextColor(Color.GRAY)
        et.setText(prefs.getString("exp_name", "claude_replies.txt") ?: "claude_replies.txt")
        et.setSelectAllOnFocus(true)
        box.addView(et, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val cancel = Button(this)
        cancel.text = "Cancel"
        cancel.isAllCaps = false
        cancel.setTextColor(Color.BLACK)
        cancel.setBackgroundColor(0xFFBDBDBD.toInt())
        val save = Button(this)
        save.text = "Save"
        save.isAllCaps = false
        save.setTextColor(Color.WHITE)
        save.setBackgroundColor(0xFF1565C0.toInt())
        val rlp1 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        rlp1.setMargins(dp(4), dp(10), dp(4), 0)
        val rlp2 = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        rlp2.setMargins(dp(4), dp(10), dp(4), 0)
        row.addView(cancel, rlp1)
        row.addView(save, rlp2)
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val type = if (Settings.canDrawOverlays(this)) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        }
        val lp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = dp(90)
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE

        cancel.setOnClickListener {
            closePanel()
            busy = false
        }
        save.setOnClickListener {
            val typed = et.text.toString().trim()
            closePanel()
            finishSave(typed)
        }
        try {
            w.addView(box, lp)
        } catch (e: Exception) {
            busy = false
            toast("Cannot show the name box: " + (e.message ?: ""))
            return
        }
        panel = box
        et.requestFocus()
        handler.postDelayed({
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(et, InputMethodManager.SHOW_IMPLICIT)
            } catch (e: Exception) {
            }
        }, 250)
    }

    private fun closePanel() {
        val p = panel
        if (p != null) {
            try {
                wm?.removeView(p)
            } catch (e: Exception) {
            }
        }
        panel = null
        handler.postDelayed({ updateVisibility() }, 400)
    }

    // The name was typed: wait for the page reading to finish, cut out the replies and save.
    private fun finishSave(typed: String) {
        if (typed.isNotEmpty()) prefs.edit().putString("exp_name", typed).apply()
        val mode = prefs.getInt("exp_mode2", 0)
        val th = captureThread
        Thread {
            val msg: String = try {
                th?.join(30000)
                val err = captureError
                if (err != null) throw Exception(err)
                val lines = captured ?: throw Exception("the screen was not read in time, try again")
                val res = buildText(lines, mode)
                if (res.first.isBlank()) {
                    "Nothing readable found on this screen (lines seen: " + lines.size + ")"
                } else {
                    val name = saveText(res.first, res.second)
                    "Saved " + res.first.length + " characters to " + name +
                        (if (res.second.isNotEmpty()) " (" + res.second + ")" else "")
                }
            } catch (e: Throwable) {
                "Save failed: " + (e.message ?: e.toString())
            }
            handler.post { busy = false }
            toast(msg)
        }.start()
    }

    // Walks the page's accessibility tree (in reading order) and collects every piece of text.
    private fun collect(root: AccessibilityNodeInfo): ArrayList<Line> {
        val out = ArrayList<Line>()
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        var count = 0
        val r = Rect()
        while (stack.isNotEmpty() && count < 60000) {
            val n = stack.removeAt(stack.size - 1)
            count++
            if (n.isEditable) continue
            val t = n.text?.toString() ?: ""
            val d = n.contentDescription?.toString() ?: ""
            val cc = n.childCount
            if (t.isNotBlank() || (d.isNotBlank() && (n.isClickable || cc == 0))) {
                n.getBoundsInScreen(r)
                val isLabel = t.isBlank()
                out.add(
                    Line(
                        if (isLabel) d else t, isLabel, r.top, r.bottom,
                        n.className?.toString() ?: "", n.isClickable
                    )
                )
            }
            for (k in cc - 1 downTo 0) {
                val c = n.getChild(k)
                if (c != null) stack.add(c)
            }
        }
        return out
    }

    private fun isMarker(l: Line): Boolean {
        val s = l.text.trim().lowercase()
        return s == "retry" || s.contains("positive feedback") || s.contains("negative feedback") ||
            s.contains("good response") || s.contains("bad response")
    }

    // The "Edit" button sits next to YOUR message, so Claude's reply starts after it.
    private fun isEdit(l: Line): Boolean {
        val s = l.text.trim().lowercase()
        return (l.label || s.length <= 12) && s.startsWith("edit")
    }

    // Every reply is followed by a row of buttons (feedback, retry). Find those rows.
    private fun findGroups(lines: List<Line>): ArrayList<IntArray> {
        val groups = ArrayList<IntArray>()
        var gs = -1
        var ge = -1
        for (i in lines.indices) {
            val l = lines[i]
            if (isMarker(l)) {
                if (gs < 0) gs = i
                ge = i
            } else if (!l.label && gs >= 0) {
                groups.add(intArrayOf(gs, ge))
                gs = -1
            }
        }
        if (gs >= 0) groups.add(intArrayOf(gs, ge))
        return groups
    }

    private fun replyStart(lines: List<Line>, from: Int, to: Int): Int {
        var start = from
        var i = from
        while (i <= to && i < lines.size) {
            if (isEdit(lines[i])) start = i + 1
            i++
        }
        return start
    }

    // mode 0 = ALL replies, 1 = last reply, 2 = whole page, 3 = debug dump
    private fun buildText(lines: List<Line>, mode: Int): Pair<String, String> {
        if (mode == 3) return Pair(debugDump(lines), "debug dump")
        if (mode == 2) return Pair(assemble(lines, 0, lines.size - 1), "whole page")
        val groups = findGroups(lines)
        if (groups.isEmpty()) {
            return Pair(assemble(lines, 0, lines.size - 1), "reply buttons not found, saved whole page")
        }
        if (mode == 1) {
            val last = groups[groups.size - 1]
            val from = if (groups.size >= 2) groups[groups.size - 2][1] + 1 else 0
            val to = last[0] - 1
            return Pair(assemble(lines, replyStart(lines, from, to), to), "last reply")
        }
        val sb = StringBuilder()
        var count = 0
        for (g in groups.indices) {
            val from = if (g == 0) 0 else groups[g - 1][1] + 1
            val to = groups[g][0] - 1
            val txt = assemble(lines, replyStart(lines, from, to), to)
            if (txt.isBlank()) continue
            count++
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("------ Reply ").append(count).append(" ------\n").append(txt)
        }
        return Pair(sb.toString(), "" + count + " replies")
    }

    // Joins the pieces: pieces on the same row are glued together, new blocks go on new lines.
    private fun assemble(lines: List<Line>, from: Int, to: Int): String {
        val gap = dp(10)
        val sb = StringBuilder()
        var prev: Line? = null
        var lastText = ""
        var i = if (from < 0) 0 else from
        val end = if (to >= lines.size) lines.size - 1 else to
        while (i <= end) {
            val l = lines[i]
            i++
            if (l.label) continue
            val tl = l.text.trim().lowercase()
            if (tl.isEmpty() || uiWords.contains(tl)) continue
            if (l.text == lastText) continue
            val p = prev
            if (p != null) {
                if (l.top < p.bottom - 1 && l.top >= p.top - 1) {
                    val a = sb.lastOrNull()
                    val b = l.text.firstOrNull()
                    val needSpace = a != null && b != null && !a.isWhitespace() && !b.isWhitespace() &&
                        ".,;:!?)]}".indexOf(b) < 0 && a != '('
                    if (needSpace) sb.append(' ')
                } else if (l.top - p.bottom > gap) {
                    sb.append("\n\n")
                } else {
                    sb.append("\n")
                }
            }
            sb.append(l.text)
            prev = l
            lastText = l.text
        }
        return sb.toString().trim()
    }

    private fun debugDump(lines: List<Line>): String {
        val sb = StringBuilder()
        for (k in lines.indices) {
            val l = lines[k]
            val t = if (l.text.length > 160) l.text.substring(0, 160) + "..." else l.text
            sb.append(k).append(if (l.label) " L " else " T ").append(l.top).append('-').append(l.bottom)
            sb.append(if (l.clickable) " click " else " ").append(l.cls).append(" | ")
            sb.append(t.replace('\n', ' ')).append('\n')
        }
        return sb.toString()
    }

    private fun findChild(tree: Uri, parentId: String, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == name) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
                }
            }
        }
        return null
    }

    // Saves into the folder chosen in Controller (button 6) with the name typed on the SAVE box.
    private fun saveText(text: String, note: String): String {
        val treeStr = prefs.getString("exp_tree", null)
            ?: throw Exception("choose the save folder in Controller first (button 6)")
        val tree = Uri.parse(treeStr)
        val parentId = DocumentsContract.getTreeDocumentId(tree)
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        var name = (prefs.getString("exp_name", "") ?: "").trim()
        if (name.isEmpty()) name = "claude_replies.txt"
        name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (!name.lowercase().endsWith(".txt")) name += ".txt"
        val append = prefs.getBoolean("exp_append", true)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val block = "==== " + stamp + (if (note.isNotEmpty()) " (" + note + ")" else "") + " ====\n" + text + "\n\n"
        val bytes = block.toByteArray(Charsets.UTF_8)
        if (append) {
            var doc: Uri? = findChild(tree, parentId, name)
            if (doc == null) {
                doc = DocumentsContract.createDocument(contentResolver, parent, "text/plain", name)
            }
            if (doc != null) {
                try {
                    val os = contentResolver.openOutputStream(doc, "wa")
                    if (os != null) {
                        os.use { it.write(bytes) }
                        return name
                    }
                } catch (e: Exception) {
                    // this storage does not support appending: fall back to numbered files below
                }
            }
        }
        val n = prefs.getInt("exp_counter", 0) + 1
        prefs.edit().putInt("exp_counter", n).apply()
        val usedName = name.substring(0, name.length - 4) + "_" + String.format(Locale.US, "%03d", n) + ".txt"
        val doc2 = DocumentsContract.createDocument(contentResolver, parent, "text/plain", usedName)
            ?: throw Exception("could not create the file")
        val os2 = contentResolver.openOutputStream(doc2, "w") ?: throw Exception("could not write the file")
        os2.use { it.write(bytes) }
        return usedName
    }
}
