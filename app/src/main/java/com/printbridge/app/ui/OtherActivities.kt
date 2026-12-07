package com.printbridge.app.ui

import android.accounts.AccountManager
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import com.printbridge.app.Config
import com.printbridge.app.cloud.DriveFile
import com.printbridge.app.core.DebugLog
import com.printbridge.app.core.HistoryItem
import com.printbridge.app.doc.DocSession
import com.printbridge.app.doc.DocumentLoader
import com.printbridge.app.doc.HtmlRenderer
import java.io.File

/** Minimal browser: load a page, then print exactly what is shown. */
class WebActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: EditText

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = Ui.column(this)
        val bar = Ui.row(this).apply { setPadding(dp(8), dp(6), dp(8), dp(6)); setBackgroundColor(Ui.BG) }
        address = EditText(this).apply {
            hint = "Type a web address"; setSingleLine(); textSize = 15f
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, id, e -> if (id == EditorInfo.IME_ACTION_GO || e?.keyCode == KeyEvent.KEYCODE_ENTER) { go(); true } else false }
        }
        bar.addView(address, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Ui.button(this, "Go") { go() }, Ui.lp(ViewGroup.LayoutParams.WRAP_CONTENT, l = dp(6)))
        root.addView(bar)
        val loading = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(loading, Ui.lp(h = dp(3)))
        web = WebView(this)
        web.settings.javaScriptEnabled = true          // this is a browser for pages the user chose to visit
        web.settings.domStorageEnabled = true
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String?) { if (!address.hasFocus()) address.setText(url ?: "") }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, p: Int) { loading.progress = if (p >= 100) 0 else p }
        }
        root.addView(web, Ui.lp(h = 0, weight = 1f))
        Ui.screen(this, "Web page", root, scroll = false, actionText = "Print") { printPage() }
        intent.getStringExtra("url")?.takeIf { it.isNotBlank() }?.let { address.setText(it); go() }
    }

    private fun go() {
        var u = address.text.toString().trim()
        if (u.isEmpty()) return
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = if (u.contains('.') && !u.contains(' ')) "https://$u" else "https://www.google.com/search?q=" + java.net.URLEncoder.encode(u, "UTF-8")
        address.clearFocus()
        web.loadUrl(u)
    }

    private fun printPage() {
        if (web.url.isNullOrBlank()) { toast("Open a page first"); return }
        val layout = Flow.defaultLayout(this)
        val mm = DocumentLoader.contentMm(layout)
        val out = File(File(cacheDir, "work").apply { mkdirs() }, "web-${System.nanoTime()}.pdf")
        val title = web.title?.takeIf { it.isNotBlank() } ?: web.url ?: "Web page"
        Flow.load(this) { cb ->
            HtmlRenderer.export(web, mm[0], mm[1], out) { err ->
                if (err != null) cb(null, err) else DocumentLoader.fromPdf(this, out, title, cb)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else finish() }

    override fun onDestroy() { super.onDestroy(); if (::web.isInitialized) web.destroy() }
}

/** Browse and search the signed-in account's Google Drive and print a file from it. */
class DriveActivity : Activity() {
    private lateinit var list: LinearLayout
    private val stack = ArrayList<Pair<String, String>>()   // folder id, name
    private var search = ""

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        list = Ui.column(this, 16)
        Ui.screen(this, "Google Drive", list, actionText = "Search") {
            Ui.prompt(this, "Search Drive by name", search) { search = it; load() }
        }
        stack.add("root" to "My Drive")
    }

    override fun onResume() { super.onResume(); load() }

    private fun load() {
        list.removeAllViews()
        if (!app.auth.signedIn) {
            list.addView(Ui.text(this, "Sign in with Google to print files from your Drive.", 15f).apply { setPadding(dp(4), dp(8), dp(4), dp(12)) })
            list.addView(Ui.button(this, "Open Account", true) { startActivity(Intent(this, AccountActivity::class.java)) })
            return
        }
        list.addView(Ui.section(this, if (search.isNotBlank()) "Results for \"$search\"" else stack.joinToString(" / ") { it.second }))
        if (search.isNotBlank()) list.addView(Ui.item(this, "Clear search") { search = ""; load() })
        else if (stack.size > 1) list.addView(Ui.item(this, "Up one level") { stack.removeAt(stack.size - 1); load() })
        val wait = Ui.text(this, "Loading…", 15f, Ui.MUTED).apply { setPadding(dp(4), dp(8), 0, 0) }
        list.addView(wait)
        val folder = stack[stack.size - 1].first
        val q = search
        app.io.execute {
            val r = runCatching { app.drive.list(folder, q) }
            runOnUiThread {
                if (isFinishing || q != search || folder != stack[stack.size - 1].first) return@runOnUiThread
                list.removeView(wait)
                r.onFailure {
                    list.addView(Ui.text(this, it.message ?: "Could not reach Google Drive", 15f, Ui.BAD).apply { setPadding(dp(4), dp(8), dp(4), dp(12)) })
                    list.addView(Ui.button(this, "Try again", true) { load() })
                }
                r.onSuccess { files ->
                    if (files.isEmpty()) list.addView(Ui.text(this,
                        if (q.isNotBlank()) "No file in Drive matches \"$q\"." else "This folder has no files yet.", 15f, Ui.MUTED).apply { setPadding(dp(4), dp(8), dp(4), 0) })
                    for (f in files) list.addView(Ui.item(this, f.name,
                        if (f.folder) "Folder" else if (f.native) "Google document, printed as PDF" else android.text.format.Formatter.formatShortFileSize(this, f.size)) { open(f) })
                }
            }
        }
    }

    private fun open(f: DriveFile) {
        if (f.folder) { search = ""; stack.add(f.id to f.name); load(); return }
        Flow.load(this) { cb ->
            app.io.execute {
                try {
                    val local = app.drive.download(f, File(cacheDir, "work/drive-${System.nanoTime()}"))
                    DocumentLoader.openFile(this, local, f.name, Flow.defaultLayout(this), cb)
                } catch (e: Exception) { runOnUiThread { cb(null, e.message ?: e.toString()) } }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (search.isNotBlank()) { search = ""; load() } else if (stack.size > 1) { stack.removeAt(stack.size - 1); load() } else finish()
    }
}

class HistoryActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        list = Ui.column(this, 16)
        Ui.screen(this, "Print history", list)
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        list.removeAllViews()
        val items = app.store.history()
        if (items.isEmpty()) {
            list.addView(Ui.text(this, "Jobs you print show up here, on every device signed in to the same Google account.", 15f, Ui.MUTED).apply { setPadding(dp(4), dp(8), dp(4), dp(12)) })
            list.addView(Ui.button(this, "Print a document", true) { finish() })
        }
        for (h in items) {
            val whenText = DateUtils.getRelativeTimeSpanString(h.time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            val row = Ui.item(this, h.title.ifBlank { "Untitled" }, "${h.printerName}, $whenText, ${h.sheets} sheet(s)" + (if (h.copies > 1) " × ${h.copies}" else ""),
                if (h.ok) "Printed" else "Failed", if (h.ok) Ui.GOOD else Ui.BAD) { details(h) }
            list.addView(row)
        }
    }

    private fun details(h: HistoryItem) {
        val l = h.layout
        val summary = "${h.message}\n\nPaper ${l.paper.label}, ${if (l.landscape) "landscape" else "portrait"}, ${l.nUp} per sheet, " +
            "${if (l.color) "colour" else "black and white"}, margins ${l.marginL}/${l.marginT}/${l.marginR}/${l.marginB} mm"
        Ui.choose(this, h.title, listOf("Reprint with the same layout", "Details", "Remove from history")) { i ->
            when (i) {
                0 -> reprint(h)
                1 -> Ui.info(this, h.title, summary)
                2 -> { app.store.deleteHistory(h.id); render() }
            }
        }
    }

    private fun reprint(h: HistoryItem) {
        val files = h.files.map { File(it) }.filter { it.exists() }
        if (files.isEmpty()) { Ui.info(this, "Source not on this device", "The original file was printed from another device or has been cleared. Open the document again to print it."); return }
        val printer = app.store.profile(h.printerId)?.id
        Flow.load(this, printer, h.layout.copy()) { cb ->
            if (h.kind == DocSession.KIND_IMAGE && files.size > 1) DocumentLoader.openUris(this, files.map { android.net.Uri.fromFile(it) }, h.layout, cb)
            else DocumentLoader.openFile(this, files[0], h.title, h.layout, cb)
        }
    }
}

/** Google account link, sync status and the driver catalog location. */
class AccountActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        list = Ui.column(this, 16)
        Ui.screen(this, "Account and sync", list)
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        list.removeAllViews()
        list.addView(Ui.section(this, "Google account"))
        val name = app.auth.accountName
        if (name == null) {
            list.addView(Ui.text(this, "Link a Google account to keep your printer profiles, layouts, settings and print history in your own Google Drive, and to print files from Drive.", 15f, Ui.MUTED).apply { setPadding(dp(4), 0, dp(4), dp(12)) })
            list.addView(Ui.button(this, "Sign in with Google", true) {
                runCatching { startActivityForResult(app.auth.chooseIntent(), REQ_ACCOUNT) }.onFailure { Ui.info(this, "Google account", "This device has no Google account service.") }
            })
        } else {
            val last = app.sync.lastSync
            val status = when {
                app.sync.lastError.isNotBlank() -> "Last attempt failed: ${app.sync.lastError}"
                last == 0L -> "Not synced yet"
                else -> "Synced " + DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            }
            list.addView(Ui.item(this, name, status))
            list.addView(Ui.button(this, "Sync now", true) { syncNow() }, Ui.lp(b = dp(8)))
            list.addView(Ui.button(this, "Sign out") {
                Ui.confirm(this, "Sign out? Data stays on this device and in your Drive.", "Sign out") { app.io.execute { app.auth.signOut(); runOnUiThread { render() } } }
            })
        }

        list.addView(Ui.section(this, "Printer drivers"))
        val url = app.catalogUrl()
        list.addView(Ui.item(this, "Driver catalog", url.ifBlank { "Not set — only bundled drivers are used" }, "Edit") {
            Ui.prompt(this, "Driver catalog URL (index.json)", url, "https://…/driver-catalog/index.json") { v ->
                if (v.isNotBlank() && !v.startsWith("https://")) Ui.info(this, "Driver catalog", "Use an https:// address so driver downloads cannot be tampered with.")
                else { app.store.putSetting("catalogUrl", v); render() }
            }
        })
        val packs = app.drivers.all()
        val downloaded = app.drivers.installed().map { it.id }.toSet()
        list.addView(Ui.item(this, "${packs.size} drivers available", packs.joinToString("\n") { "${it.name} v${it.version}" + if (it.id in downloaded) "  (downloaded)" else "" }))

        list.addView(Ui.section(this, "Diagnostics"))
        list.addView(Ui.button(this, "Copy debug log") {
            val text = DebugLog.read(this).ifBlank { "No steps recorded yet." }
            (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("PrintBridge debug log", text))
            toast("Debug log copied. Paste it into the chat.")
        })

        list.addView(Ui.section(this, "About"))
        list.addView(Ui.text(this, "PrintBridge ${Config.VERSION}", 13f, Ui.MUTED).apply { setPadding(dp(4), 0, 0, dp(16)) })
    }

    private fun syncNow() {
        val p = Ui.Progress(this, "Syncing…")
        app.io.execute {
            val err = app.sync.syncNow()
            runOnUiThread { p.dismiss(); render(); if (err != null) Ui.info(this, "Sync failed", err) else toast("Everything is up to date") }
        }
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_ACCOUNT || res != RESULT_OK) return
        val name = data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME) ?: return
        app.auth.authorize(this, name) { err ->
            if (err != null) Ui.info(this, "Sign-in failed", "$err\n\nIf this keeps happening, check the Google Cloud setup steps in the README (OAuth client for this app's package and signing key, Drive API enabled).")
            else { render(); syncNow() }
        }
    }

    companion object { const val REQ_ACCOUNT = 10 }
}
