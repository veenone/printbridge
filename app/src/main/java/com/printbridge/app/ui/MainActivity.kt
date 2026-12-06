package com.printbridge.app.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.printbridge.app.doc.DocumentLoader
import java.io.File

/** Home: pick where the thing to print comes from. Also the target of Share / Open-with from other apps. */
class MainActivity : Activity() {
    private lateinit var printerCard: LinearLayout
    private var captureFile: File? = null

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        captureFile = b?.getString("capture")?.let { File(it) }
        val root = Ui.column(this, 16)

        root.addView(Ui.section(this, "Printer"))
        printerCard = Ui.column(this)
        root.addView(printerCard)

        root.addView(Ui.section(this, "Print from"))
        val tiles: List<Triple<String, String, () -> Unit>> = listOf(
            Triple("📄", "Files", { pickFile() }), Triple("🖼️", "Pictures", { pickImages() }),
            Triple("📷", "Camera", { camera() }), Triple("📋", "Clipboard", { clipboard() }),
            Triple("🌐", "Web page", { web() }), Triple("☁️", "Google Drive", { drive() }))
        for (pair in tiles.chunked(3)) {
            val r = Ui.row(this)
            pair.forEachIndexed { i, t ->
                val tile = Ui.column(this, 10).apply {
                    gravity = Gravity.CENTER
                    background = Ui.shape(this@MainActivity, Ui.WHITE, 14, Ui.LINE)
                    minimumHeight = dp(96); isClickable = true; isFocusable = true
                    contentDescription = t.second
                    setOnClickListener { t.third() }
                }
                tile.addView(Ui.text(this, t.first, 28f).apply { gravity = Gravity.CENTER })
                tile.addView(Ui.text(this, t.second, 13f, Ui.TEXT, true).apply { gravity = Gravity.CENTER })
                r.addView(tile, Ui.lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f, l = if (i == 0) 0 else dp(8)))
            }
            root.addView(r, Ui.lp(b = dp(8)))
        }
        root.addView(Ui.text(this, "Office documents, Markdown, PDF, text and pictures are supported. You can also use Share → PrintBridge from any app.", 13f, Ui.MUTED)
            .apply { setPadding(dp(4), dp(4), dp(4), dp(4)) })

        root.addView(Ui.section(this, "More"))
        root.addView(Ui.item(this, "Print history", "Reprint or review earlier jobs") { startActivity(Intent(this, HistoryActivity::class.java)) })
        root.addView(Ui.item(this, "Account and sync", "Google account, driver catalog") { startActivity(Intent(this, AccountActivity::class.java)) })

        Ui.screen(this, "PrintBridge", root, back = false)
        if (b == null) handle(intent)
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); captureFile?.let { out.putString("capture", it.path) } }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); handle(i) }

    override fun onResume() {
        super.onResume()
        printerCard.removeAllViews()
        val p = app.store.defaultPrinter()
        val open = { startActivity(Intent(this, PrintersActivity::class.java)) }
        if (p == null) printerCard.addView(Ui.item(this, "No printer yet", "Tap to find one on Wi-Fi, Ethernet or USB", "Add", open))
        else printerCard.addView(Ui.item(this, p.name, p.address() + "\n" + (app.drivers.get(p.driverId)?.name ?: "Driver chosen by printer"), "Change", open))
    }

    @Suppress("DEPRECATION")
    private fun handle(i: Intent?) {
        i ?: return
        when (i.action) {
            Intent.ACTION_SEND -> {
                val stream = i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = i.getStringExtra(Intent.EXTRA_TEXT)
                if (stream != null) open(listOf(stream)) else if (!text.isNullOrBlank()) openText(text)
            }
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { if (it.isNotEmpty()) open(it) }
            Intent.ACTION_VIEW -> i.data?.let { if (it.scheme == "http" || it.scheme == "https") web(it.toString()) else open(listOf(it)) }
        }
    }

    private fun open(uris: List<Uri>) = Flow.load(this) { cb -> DocumentLoader.openUris(this, uris, Flow.defaultLayout(this), cb) }

    private fun openText(text: String) {
        val t = text.trim()
        if (Regex("^https?://\\S+$").matches(t)) web(t)
        else Flow.load(this) { cb -> DocumentLoader.openText(this, text, "Clipboard text", Flow.defaultLayout(this), cb) }
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        runCatching { startActivityForResult(i, REQ_FILE) }.onFailure { toast("No file picker is available on this device") }
    }

    private fun pickImages() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        runCatching { startActivityForResult(i, REQ_IMAGES) }.onFailure { toast("No picture picker is available on this device") }
    }

    private fun camera() {
        val f = File(File(cacheDir, "capture").apply { mkdirs() }, "photo-${System.currentTimeMillis()}.jpg")
        f.createNewFile()
        captureFile = f
        val uri = Uri.parse("content://$packageName.capture/${f.name}")
        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri("photo", uri)
        runCatching { startActivityForResult(i, REQ_CAMERA) }.onFailure { toast("No camera app is available on this device") }
    }

    private fun clipboard() {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val item = if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
        when {
            item == null -> toast("The clipboard is empty")
            item.uri != null -> open(listOf(item.uri))
            else -> item.coerceToText(this)?.toString()?.takeIf { it.isNotBlank() }?.let { openText(it) } ?: toast("The clipboard has nothing printable")
        }
    }

    private fun web(url: String = "") = startActivity(Intent(this, WebActivity::class.java).putExtra("url", url))
    private fun drive() = startActivity(Intent(this, DriveActivity::class.java))

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (res != RESULT_OK) return
        when (req) {
            REQ_FILE -> data?.data?.let { open(listOf(it)) }
            REQ_IMAGES -> {
                val uris = ArrayList<Uri>()
                data?.clipData?.let { c -> for (k in 0 until c.itemCount) c.getItemAt(k).uri?.let { uris.add(it) } }
                if (uris.isEmpty()) data?.data?.let { uris.add(it) }
                if (uris.isNotEmpty()) open(uris)
            }
            REQ_CAMERA -> captureFile?.takeIf { it.length() > 0 }?.let { f ->
                Flow.load(this) { cb -> DocumentLoader.openFile(this, f, "Camera photo", Flow.defaultLayout(this), cb) }
            } ?: toast("No photo was taken")
        }
    }

    companion object { const val REQ_FILE = 1; const val REQ_IMAGES = 2; const val REQ_CAMERA = 3 }
}
