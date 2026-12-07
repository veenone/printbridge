package com.printbridge.app.doc

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.print.PdfBridge
import android.print.PrintAttributes
import android.provider.OpenableColumns
import android.view.View
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.printbridge.app.App
import android.os.Handler
import android.os.Looper
import com.printbridge.app.core.DebugLog
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.layout.LayoutMath
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** One document the user is about to print. Lives in memory (App.sessions) while Preview is open. */
class DocSession(val id: String, var title: String, val kind: String, val dir: File) {
    /** One PDF, or one-or-more images. */
    var files: List<File> = emptyList()
    /** Set when the document was converted to HTML, so it can be re-flowed for another paper size. */
    var html: String? = null
    var source: PageSource? = null
    var reflowKey: String = ""

    fun open() {
        source?.close()
        source = if (kind == KIND_IMAGE) ImageSource(files) else PdfSource(files[0])
    }

    companion object {
        const val KIND_PDF = "pdf"; const val KIND_IMAGE = "image"; const val KIND_HTML = "document"; const val KIND_WEB = "web"
    }
}

/** HTML (or a live web page) -> paginated PDF using the system WebView. Main thread only. */
object HtmlRenderer {
    private val live = HashSet<WebView>()
    // Main-thread handler, not wv.postDelayed: a WebView never attached to a window never runs its own delayed posts.
    private val main = Handler(Looper.getMainLooper())

    fun toPdf(ctx: Context, html: String, wMm: Float, hMm: Float, out: File, cb: (String?) -> Unit) {
        val wv = WebView(ctx.applicationContext)
        live.add(wv)
        wv.settings.javaScriptEnabled = false          // converted documents are data, never run their scripts
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.setInitialScale(100)
        val wPx = Math.round(wMm / 25.4f * 96); val hPx = Math.round(hMm / 25.4f * 96)
        wv.measure(View.MeasureSpec.makeMeasureSpec(wPx, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(hPx, View.MeasureSpec.EXACTLY))
        wv.layout(0, 0, wPx, hPx)
        var finished = false
        var loaded = false
        // One exit for every path, and a watchdog: a WebView that never calls back must not leave the progress dialog up forever.
        fun end(err: String?) { if (finished) return; finished = true; live.remove(wv); wv.destroy(); DebugLog.log(ctx, "html->pdf end: ${err ?: "ok"}"); cb(err) }
        DebugLog.log(ctx, "html->pdf start: ${wPx}x${hPx}px, ${html.length} chars")
        main.postDelayed({ end("Preparing the document took too long. Try again.") }, 30_000)
        wv.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String?) {
                if (loaded || finished) return
                loaded = true
                DebugLog.log(ctx, "html->pdf page loaded, exporting")
                main.postDelayed({ export(v, wMm, hMm, out) { err -> end(err) } }, 350)
            }
            override fun onReceivedError(v: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) end("Could not lay out document: ${err.description}")
            }
        }
        wv.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    /** Export whatever `wv` currently shows. Used for converted documents and for the in-app browser. */
    fun export(wv: WebView, wMm: Float, hMm: Float, out: File, cb: (String?) -> Unit) {
        try {
            val mils = { mm: Float -> Math.max(1, Math.round(mm / 25.4f * 1000)) }
            val attrs = PrintAttributes.Builder()
                .setMediaSize(PrintAttributes.MediaSize("pb", "PrintBridge", mils(wMm), mils(hMm)))
                .setResolution(PrintAttributes.Resolution("pb", "PrintBridge", 300, 300))
                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                .setColorMode(PrintAttributes.COLOR_MODE_COLOR)
                .build()
            val adapter = wv.createPrintDocumentAdapter("PrintBridge")
            PdfBridge.write(adapter, attrs, out) { ok, _ ->
                if (ok) cb(null) else cb(runCatching { drawPages(wv, wMm, hMm, out); null as String? }.getOrElse { "PDF export failed: ${it.message}" })
            }
        } catch (t: Throwable) {
            cb(runCatching { drawPages(wv, wMm, hMm, out); null as String? }.getOrElse { "PDF export failed: ${it.message}" })
        }
    }

    /** Fallback path: draw the laid-out WebView into PDF pages ourselves. */
    @Suppress("DEPRECATION")
    private fun drawPages(wv: WebView, wMm: Float, hMm: Float, out: File) {
        val wPx = Math.round(wMm / 25.4f * 96); val pagePx = Math.round(hMm / 25.4f * 96)
        val scale = if (wv.width > 0) wPx.toFloat() / wv.width else 1f
        val total = Math.max(pagePx, Math.round(wv.contentHeight * wv.scale * scale))
        val doc = PdfDocument()
        val wPt = Math.round(wMm / 25.4f * 72); val hPt = Math.round(hMm / 25.4f * 72)
        val pages = Math.min(500, (total + pagePx - 1) / pagePx)
        for (p in 0 until pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(wPt, hPt, p + 1).create())
            val c = page.canvas
            c.scale(0.75f * scale, 0.75f * scale)
            c.translate(0f, -(p * pagePx) / scale)
            wv.draw(c)
            doc.finishPage(page)
        }
        FileOutputStream(out).use { doc.writeTo(it) }
        doc.close()
    }
}

object DocumentLoader {
    private val IMAGE = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
    private val TEXT = setOf("txt", "text", "log", "ini", "conf", "cfg", "json", "xml", "yaml", "yml", "toml", "properties",
        "kt", "java", "py", "cs", "js", "ts", "c", "h", "cpp", "go", "rs", "sh", "bat", "ps1", "sql", "tex")

    private fun app(ctx: Context) = ctx.applicationContext as App

    private fun newSession(ctx: Context, title: String, kind: String): DocSession {
        val id = UUID.randomUUID().toString()
        val dir = File(ctx.cacheDir, "work/$id").apply { mkdirs() }
        return DocSession(id, title, kind, dir)
    }

    fun displayName(ctx: Context, uri: Uri): String {
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    }

    private fun extFor(ctx: Context, uri: Uri, name: String): String {
        val e = name.substringAfterLast('.', "").lowercase()
        if (e.isNotEmpty() && e.length <= 5) return e
        return when (val mime = ctx.contentResolver.getType(uri) ?: "") {
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"; "text/markdown" -> "md"; "text/html" -> "html"; "text/csv" -> "csv"
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
            else -> if (mime.startsWith("image/")) mime.substringAfter('/').replace("jpeg", "jpg") else ""
        }
    }

    /** Open what the user picked or shared. Several images become one multi-page job. */
    fun openUris(ctx: Context, uris: List<Uri>, layout: LayoutConfig, cb: (DocSession?, String?) -> Unit) {
        val app = app(ctx)
        app.io.execute {
            try {
                val staging = File(ctx.cacheDir, "work/in-${UUID.randomUUID()}").apply { mkdirs() }
                val copies = uris.mapIndexed { i, uri ->
                    val name = displayName(ctx, uri)
                    val ext = extFor(ctx, uri, name)
                    val f = File(staging, "$i." + ext.ifEmpty { "bin" })
                    (ctx.contentResolver.openInputStream(uri) ?: throw java.io.IOException("Cannot read $name")).use { i2 -> f.outputStream().use { i2.copyTo(it) } }
                    name to f
                }
                val images = copies.filter { it.second.extension in IMAGE }
                if (images.size > 1 || (images.size == 1 && copies.size == 1)) {
                    val title = if (images.size == 1) images[0].first else "${images.size} pictures"
                    finishFiles(ctx, title, DocSession.KIND_IMAGE, images.map { it.second }, cb)
                } else openFile(ctx, copies[0].second, copies[0].first, layout, cb)
            } catch (e: Exception) { app.main.post { cb(null, e.message ?: e.toString()) } }
        }
    }

    /** Open a local file (Drive download, camera capture, history reprint). */
    fun openFile(ctx: Context, file: File, title: String, layout: LayoutConfig, cb: (DocSession?, String?) -> Unit) {
        val app = app(ctx)
        app.io.execute {
            try {
                var ext = file.extension.lowercase()
                val head = ByteArray(8).also { b -> file.inputStream().use { it.read(b) } }
                if (String(head, 0, 4, Charsets.ISO_8859_1) == "%PDF") ext = "pdf"
                if (ext == "bin" || ext.isEmpty()) ext = sniff(file, head)
                when (ext) {
                    "pdf" -> finishFiles(ctx, title, DocSession.KIND_PDF, listOf(file), cb)
                    in IMAGE -> finishFiles(ctx, title, DocSession.KIND_IMAGE, listOf(file), cb)
                    "doc", "xls", "ppt" -> throw IllegalArgumentException(
                        "Legacy .$ext files are not supported yet. Save the file as .${ext}x or PDF and try again.")
                    else -> {
                        val html = when (ext) {
                            "docx", "docm" -> Docx.toHtml(file)
                            "xlsx", "xlsm" -> Xlsx.toHtml(file)
                            "pptx", "ppsx" -> Pptx.toHtml(file)
                            "odt", "ods" -> Odf.toHtml(file)
                            "md", "markdown" -> Markdown.toHtml(readText(file))
                            "csv", "tsv" -> Csv.toHtml(readText(file).let { if (ext == "tsv") it.replace('\t', ',') else it })
                            "rtf" -> Rtf.toHtml(readText(file))
                            "html", "htm", "xhtml" -> readText(file)
                            in TEXT -> PlainText.toHtml(readText(file))
                            else -> if (head.none { it.toInt() == 0 }) PlainText.toHtml(readText(file))
                                    else throw IllegalArgumentException("Unsupported file type" + if (ext.isNotEmpty()) " .$ext" else "")
                        }
                        finishHtml(ctx, title, html, layout, cb)
                    }
                }
            } catch (e: Throwable) { app.main.post { cb(null, e.message ?: e.toString()) } }
        }
    }

    /** Clipboard text. Markdown is detected by its markers; everything else prints as plain text. */
    fun openText(ctx: Context, text: String, title: String, layout: LayoutConfig, cb: (DocSession?, String?) -> Unit) {
        val md = Regex("(?m)^(#{1,6} |[-*+] |\\d+\\. |```|> |\\|.+\\|)").containsMatchIn(text) || text.contains("**")
        val html = if (md) Markdown.toHtml(text) else PlainText.toHtml(text)
        app(ctx).io.execute { finishHtml(ctx, title, html, layout, cb) }
    }

    /** Open ready-made HTML (test page). */
    fun openHtml(ctx: Context, html: String, title: String, layout: LayoutConfig, cb: (DocSession?, String?) -> Unit) {
        app(ctx).io.execute { finishHtml(ctx, title, html, layout, cb) }
    }

    private fun sniff(file: File, head: ByteArray): String {
        if (head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte()) return "png"
        if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte()) return "jpg"
        if (head[0] == 'G'.code.toByte() && head[1] == 'I'.code.toByte()) return "gif"
        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) return runCatching {
            Pkg(file).use { p -> when {
                p.has("word/document.xml") -> "docx"; p.has("xl/workbook.xml") -> "xlsx"
                p.has("ppt/presentation.xml") -> "pptx"; p.has("content.xml") -> "odt"; else -> ""
            } }
        }.getOrDefault("")
        if (String(head, 0, 5, Charsets.ISO_8859_1) == "{\\rtf") return "rtf"
        return ""
    }

    private fun readText(f: File): String {
        val b = f.readBytes()
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val off = if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) 3 else 0
        val utf = String(b, off, b.size - off, Charsets.UTF_8)
        return if (utf.count { it == '�' } > 2) String(b, charset("windows-1252")) else utf
    }

    private fun finishFiles(ctx: Context, title: String, kind: String, files: List<File>, cb: (DocSession?, String?) -> Unit) {
        val app = app(ctx)
        try {
            val s = newSession(ctx, title, kind)
            s.files = files.mapIndexed { i, f ->
                val dst = File(s.dir, "$i." + (if (kind == DocSession.KIND_PDF) "pdf" else f.extension.ifEmpty { "jpg" }))
                if (f.absolutePath != dst.absolutePath) f.copyTo(dst, true)
                dst
            }
            s.open()
            if (s.source!!.pageCount == 0) throw java.io.IOException("The document has no pages")
            app.sessions[s.id] = s
            app.main.post { cb(s, null) }
        } catch (e: SecurityException) {
            app.main.post { cb(null, "This PDF is password protected. Remove the password and try again.") }
        } catch (e: Throwable) { app.main.post { cb(null, e.message ?: e.toString()) } }
    }

    private fun finishHtml(ctx: Context, title: String, html: String, layout: LayoutConfig, cb: (DocSession?, String?) -> Unit) {
        val s = newSession(ctx, title, DocSession.KIND_HTML)
        s.html = html
        reflow(ctx, s, layout) { err ->
            if (err == null) { app(ctx).sessions[s.id] = s; cb(s, null) } else cb(null, err)
        }
    }

    fun reflowKey(l: LayoutConfig): String = "${l.paper}|${l.customWmm}|${l.customHmm}|${l.landscape}|${l.marginL}|${l.marginT}|${l.marginR}|${l.marginB}"

    /** Printable area the HTML is flowed into: paper minus margins, so the layout engine can place it 1:1. */
    fun contentMm(l: LayoutConfig): FloatArray {
        val p = LayoutMath.paperMm(l)
        val w = Math.max(20f, p[0] - l.marginL - l.marginR)
        val h = if (l.paper.roll) 297f else Math.max(20f, p[1] - l.marginT - l.marginB)
        return floatArrayOf(w, h)
    }

    /** (Re)generate the PDF of an HTML-backed session for the given paper. Callback on the main thread. */
    fun reflow(ctx: Context, s: DocSession, layout: LayoutConfig, cb: (String?) -> Unit) {
        val app = app(ctx)
        val html = s.html ?: run { app.main.post { cb(null) }; return }
        val key = reflowKey(layout)
        val mm = contentMm(layout)
        app.main.post {
            val out = File(s.dir, "flow-${System.nanoTime()}.pdf")
            HtmlRenderer.toPdf(ctx, html, mm[0], mm[1], out) { err ->
                if (err != null) { cb(err); return@toPdf }
                app.io.execute {
                    try {
                        val old = s.files
                        s.files = listOf(out); s.open(); s.reflowKey = key
                        old.forEach { it.delete() }
                        app.main.post { cb(null) }
                    } catch (e: Throwable) { app.main.post { cb(e.message ?: e.toString()) } }
                }
            }
        }
    }

    /** Wrap an already exported PDF (in-app browser) as a session. */
    fun fromPdf(ctx: Context, pdf: File, title: String, cb: (DocSession?, String?) -> Unit) {
        app(ctx).io.execute { finishFiles(ctx, title, DocSession.KIND_WEB, listOf(pdf), cb) }
    }
}
