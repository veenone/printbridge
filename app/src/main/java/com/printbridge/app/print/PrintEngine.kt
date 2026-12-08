package com.printbridge.app.print

import android.graphics.Bitmap
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import com.printbridge.app.App
import com.printbridge.app.core.Connection
import com.printbridge.app.core.DebugLog
import com.printbridge.app.core.Duplex
import com.printbridge.app.core.HistoryItem
import com.printbridge.app.core.Language
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.core.Paper
import com.printbridge.app.core.PrinterProfile
import com.printbridge.app.core.Protocol
import com.printbridge.app.core.ScaleMode
import com.printbridge.app.doc.DocSession
import com.printbridge.app.driver.DeviceIdentity
import com.printbridge.app.driver.DriverPack
import com.printbridge.app.driver.DriverRepository
import com.printbridge.app.encode.Encoder
import com.printbridge.app.encode.JobSpec
import com.printbridge.app.layout.BitmapPage
import com.printbridge.app.layout.Compositor
import com.printbridge.app.layout.LayoutMath
import com.printbridge.app.net.IppClient
import com.printbridge.app.net.IppRequest
import com.printbridge.app.net.IppResponse
import com.printbridge.app.net.LprClient
import com.printbridge.app.net.RawClient
import com.printbridge.app.usb.IppUsb
import com.printbridge.app.net.TlsRequired
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class PrintResult(val ok: Boolean, val message: String, val sheets: Int)

/** Reads the printer's own identity over whichever link it is on. All calls block; run them off the main thread. */
object Detector {
    private val MIME_CMD = mapOf(
        "application/pdf" to "PDF", "image/pwg-raster" to "PWGRaster", "image/urf" to "URF",
        "application/vnd.hp-pcl" to "PCL", "application/postscript" to "POSTSCRIPT", "image/jpeg" to "JPEG")

    fun ippUri(protocol: Protocol, host: String, port: Int, path: String): String =
        (if (protocol == Protocol.IPPS) "ipps" else "ipp") + "://" + (if (host.contains(':')) "[$host]" else host) + ":$port/" + path.trimStart('/')

    fun ipp(app: App, p: PrinterProfile): Pair<DeviceIdentity, IppResponse> {
        val client = IppClient({ app.binder.open(p.connection, it) }, p.tlsPin) { p.tlsPin = it }
        val r = try { client.getAttributes(ippUri(p.protocol, p.host, p.port, p.path)) } catch (e: TlsRequired) {
            // The printer refuses plain IPP: remember that, so the saved profile talks ipps:// on the same port.
            if (p.protocol != Protocol.IPP) throw e
            p.protocol = Protocol.IPPS
            client.getAttributes(ippUri(p.protocol, p.host, p.port, p.path))
        }
        if (!r.ok && r.attrs.isEmpty()) throw IOException("Printer rejected the IPP query (status 0x%04x)".format(r.status))
        val formats = r.strings("document-format-supported").mapNotNull { MIME_CMD[it.lowercase()] }
        val raw = r.string("printer-device-id")
        val base = if (raw.isNotBlank()) DeviceIdentity.parse1284(raw) else DeviceIdentity.fromProduct(r.string("printer-make-and-model"))
        val cmd = (base.cmd + formats).distinct()
        return DeviceIdentity(base.mfg, base.mdl, cmd, "MFG:${base.mfg};MDL:${base.mdl};CMD:${cmd.joinToString(",")};") to r
    }

    fun raw(app: App, conn: Connection, host: String, port: Int): DeviceIdentity? {
        val id = runCatching { RawClient.pjlInfoId(app.binder.socket(conn, host, port, 4000)) }.getOrNull() ?: return null
        return DeviceIdentity.fromProduct(id, listOf("PJL", "PCL"))
    }
}

/** Layout -> sheets -> printer language -> transport. One blocking call per job. */
class PrintEngine(private val app: App) {

    /** `progress` gets a stage message and how far the whole job is, 0..1. */
    fun print(s: DocSession, p: PrinterProfile, l: LayoutConfig, progress: (String, Float) -> Unit): PrintResult {
        val spoolDir = File(app.cacheDir, "spool").apply { mkdirs() }
        DebugLog.log(app, "print: ${p.name}, ${p.protocol}, ${p.connection}, driver '${p.driverId}', ${s.kind}")
        val spools = ArrayList<File>()
        var sheets = 0
        var bridge: IppUsb? = null
        val result = try {
            val src = s.source ?: throw IOException("Document is not open")
            val pack = app.drivers.get(p.driverId)
            val usbDev = if (p.protocol == Protocol.USB) app.usb.find(p.usbVid, p.usbPid) else null
            usbDev?.let { DebugLog.log(app, "usb interfaces (class/subclass/protocol): ${app.usb.interfaces(it)}") }
            bridge = usbDev?.takeIf { app.usb.hasPermission(it) }?.let { app.usb.ippBridge(it) }
            val ipp = p.protocol == Protocol.IPP || p.protocol == Protocol.IPPS || bridge != null
            val uri = if (bridge != null) "ipp://localhost/${p.path.trimStart('/')}" else Detector.ippUri(p.protocol, p.host, p.port, p.path)
            val client = IppClient({ bridge?.open(it) ?: app.binder.open(p.connection, it) }, p.tlsPin) { pin -> p.tlsPin = pin; app.store.putProfile(p) }
            var caps: IppResponse? = null
            if (ipp) {
                progress("Contacting printer", 0.05f)
                DebugLog.log(app, "print: asking printer for capabilities at $uri")
                caps = client.getAttributes(uri)
                DebugLog.log(app, "print: capabilities answered, status 0x%04x".format(caps.status))
            }

            val language = chooseLanguage(pack, caps) ?: throw IOException(
                if (p.protocol == Protocol.USB) "This printer's USB language (ESC/P-R) is not supported yet. Print to it over Wi-Fi."
                else "No driver is bound to this printer. Open Printers and run Detect driver.")
            DebugLog.log(app, "print: language ${language.name}")
            val color = l.color && (pack?.color ?: true) && colorOk(language, caps)
            val dpi = chooseDpi(language, l, pack, caps)
            val layout = l.copy(color = color)
            if (pack != null) LayoutMath.clampMargins(layout, pack.minMarginMm)
            val rollDots = if (layout.paper.roll) (pack?.rollDots ?: 0) else 0

            val pages = LayoutMath.parseRange(layout.pageRange, src.pageCount)
            if (pages.isEmpty()) throw IOException("Page range selects no pages")
            val perSheet = if (layout.paper.roll) 1 else Math.max(1, layout.nUp)
            val groups = pages.chunked(perSheet)
            sheets = groups.size
            val copies = Math.max(1, layout.copies)

            val passthrough = language == Language.PDF && (s.kind == DocSession.KIND_PDF || s.kind == DocSession.KIND_WEB) &&
                layout.nUp == 1 && layout.scaleMode == ScaleMode.FIT && layout.offsetX == 0f && layout.offsetY == 0f &&
                layout.pageRange.isBlank() && layout.color && fullPage(layout, pack)

            val paper = LayoutMath.paperMm(layout)
            val spec = JobSpec(
                dpi = dpi, color = color, paper = layout.paper,
                widthPt = paper[0] / 25.4f * 72, heightPt = paper[1] / 25.4f * 72,
                copies = copies, duplex = if (pack?.duplex == false) Duplex.OFF else layout.duplex,
                sheets = if (language == Language.PWG || language == Language.URF) sheets * copies else sheets,
                pjl = pack?.pjl ?: false, cut = pack?.cut ?: false,
                init = DriverRepository.hex(pack?.initHex ?: ""), finish = DriverRepository.hex(pack?.finishHex ?: ""),
                jpeg = { page -> jpeg((page as BitmapPage).bitmap) })

            fun compose(i: Int, forPrinter: Boolean): Bitmap {
                progress("Rendering sheet ${i + 1} of $sheets", 0.05f + 0.45f * (i + 1) / sheets)
                return Compositor.sheet(src, groups[i], layout, dpi, rollDots, forPrinter)
            }

            // Whether the encoder itself repeats the job (true) or the printer is told the copy count (false).
            var printerCopies = false
            when {
                passthrough -> { spools += s.files[0]; printerCopies = ipp }
                language == Language.PDF -> {
                    val f = File(spoolDir, "job-${System.nanoTime()}.pdf"); spools += f
                    val doc = PdfDocument()
                    val loops = if (ipp) 1 else copies
                    printerCopies = ipp
                    var n = 0
                    repeat(loops) {
                        for (i in groups.indices) {
                            val b = compose(i, false)
                            val page = doc.startPage(PdfDocument.PageInfo.Builder(Math.round(b.width * 72f / dpi), Math.round(b.height * 72f / dpi), ++n).create())
                            page.canvas.drawBitmap(b, null, RectF(0f, 0f, b.width * 72f / dpi, b.height * 72f / dpi), null)
                            doc.finishPage(page); b.recycle()
                        }
                    }
                    f.outputStream().use { doc.writeTo(it) }; doc.close()
                }
                language == Language.JPEG -> {
                    printerCopies = true
                    for (i in groups.indices) {
                        val b = compose(i, true)
                        val f = File(spoolDir, "job-${System.nanoTime()}-$i.jpg"); spools += f
                        f.writeBytes(jpeg(b)); b.recycle()
                    }
                }
                else -> {
                    val f = File(spoolDir, "job-${System.nanoTime()}.prn"); spools += f
                    val enc = Encoder.forLanguage(language)
                    val selfCopies = language == Language.PCL5 || language == Language.PCL5C || language == Language.POSTSCRIPT
                    BufferedOutputStream(f.outputStream(), 1 shl 16).use { out ->
                        enc.begin(out, spec)
                        repeat(if (selfCopies) 1 else copies) {
                            for (i in groups.indices) { val b = compose(i, true); enc.page(out, BitmapPage(b), spec); b.recycle() }
                        }
                        enc.end(out, spec)
                    }
                }
            }

            for ((n, f) in spools.withIndex()) {
                val label = if (spools.size > 1) " (${n + 1}/${spools.size})" else ""
                val total = Math.max(1L, f.length())
                val onBytes = { sent: Long -> progress("Sending$label ${sent * 100 / total}%", 0.5f + 0.45f * sent / total) }
                progress("Sending$label", 0.5f)
                when (if (bridge != null) Protocol.IPP else p.protocol) {   // IPP-USB printers take the IPP path over the bridge
                    Protocol.IPP, Protocol.IPPS -> {
                        val r = client.printJob(uri, language.mime, s.title, f.length(), { req ->
                            if (printerCopies && copies > 1) req.int(IppRequest.INTEGER, "copies", copies)
                            val sides = caps?.strings("sides-supported") ?: emptyList()
                            val want = when (spec.duplex) { Duplex.OFF -> "one-sided"; Duplex.LONG_EDGE -> "two-sided-long-edge"; Duplex.SHORT_EDGE -> "two-sided-short-edge" }
                            if (want in sides) req.str(IppRequest.KEYWORD, "sides", want)
                            if (layout.paper != Paper.CUSTOM && !layout.paper.roll && layout.paper.ippName in (caps?.strings("media-supported") ?: emptyList()))
                                req.str(IppRequest.KEYWORD, "media", layout.paper.ippName)
                            val modes = caps?.strings("print-color-mode-supported") ?: emptyList()
                            val mode = if (color) "color" else "monochrome"
                            if (mode in modes) req.str(IppRequest.KEYWORD, "print-color-mode", mode)
                        }) { out -> copy(f, out, onBytes) }
                        DebugLog.log(app, "print: printer replied to job, status 0x%04x".format(r.status))
                        if (!r.ok) throw IOException("Printer refused the job (IPP status 0x%04x %s)".format(r.status, r.string("status-message")).trim())
                    }
                    Protocol.RAW -> f.inputStream().use { RawClient.send(app.binder.socket(p.connection, p.host, p.port), it, onBytes) }
                    Protocol.LPR -> LprClient.send(app.binder.socket(p.connection, p.host, p.port), p.path, f, s.title, onBytes)
                    Protocol.USB -> {
                        val dev = app.usb.find(p.usbVid, p.usbPid) ?: throw IOException("USB printer is not connected")
                        if (!app.usb.hasPermission(dev)) throw IOException("USB permission not granted. Open Printers and tap the printer once.")
                        f.inputStream().use { app.usb.send(dev, it, onBytes) }
                    }
                }
            }
            DebugLog.log(app, "print: done, $sheets sheet(s)")
            PrintResult(true, "Sent $sheets sheet(s)" + (if (copies > 1) " x $copies" else "") + " as ${language.name} at $dpi dpi", sheets)
        } catch (e: OutOfMemoryError) {
            PrintResult(false, "Not enough memory at this quality. Lower the DPI in the layout editor.", sheets)
        } catch (e: Throwable) {
            DebugLog.log(app, "print: failed: $e")
            PrintResult(false, e.message ?: e.toString(), sheets)
        } finally {
            bridge?.close()
            spools.filter { it.parentFile == spoolDir }.forEach { it.delete() }
        }
        record(s, p, l, result)
        return result
    }

    private fun fullPage(l: LayoutConfig, pack: DriverPack?): Boolean {
        val m = pack?.minMarginMm ?: FloatArray(4)
        return l.marginL <= m[0] + 0.01f && l.marginT <= m[1] + 0.01f && l.marginR <= m[2] + 0.01f && l.marginB <= m[3] + 0.01f
    }

    /** IPP printers tell us what they accept, so the live answer overrides a stale driver choice. */
    private fun chooseLanguage(pack: DriverPack?, caps: IppResponse?): Language? {
        val formats = caps?.strings("document-format-supported")?.map { it.lowercase() } ?: return pack?.language
        if (formats.isEmpty()) return pack?.language ?: Language.PDF
        if (pack != null && pack.language.mime.lowercase() in formats) return pack.language
        return listOf(Language.PDF, Language.PWG, Language.URF, Language.JPEG, Language.PCL5, Language.POSTSCRIPT)
            .firstOrNull { it.mime.lowercase() in formats } ?: pack?.language
    }

    private fun colorOk(lang: Language, caps: IppResponse?): Boolean {
        if (caps == null) return true
        return when (lang) {
            Language.PWG -> caps.strings("pwg-raster-document-type-supported").let { it.isEmpty() || it.any { t -> t.startsWith("srgb") } }
            Language.URF -> caps.strings("urf-supported").let { it.isEmpty() || it.any { t -> t.startsWith("SRGB") } }
            else -> caps.strings("print-color-mode-supported").let { it.isEmpty() || "color" in it }
        }
    }

    private fun chooseDpi(lang: Language, l: LayoutConfig, pack: DriverPack?, caps: IppResponse?): Int {
        var want = if (l.dpi > 0) l.dpi else pack?.defaultDpi ?: 300
        var allowed: List<Int> = pack?.dpis ?: emptyList()
        if (caps != null && lang == Language.PWG) caps.ints("pwg-raster-document-resolution-supported").let { if (it.isNotEmpty()) allowed = it }
        if (caps != null && lang == Language.URF) {
            val rs = caps.strings("urf-supported").firstOrNull { it.startsWith("RS") }?.substring(2)?.split('-')?.mapNotNull { it.toIntOrNull() }
            if (!rs.isNullOrEmpty()) allowed = rs
        }
        if (lang == Language.PDF || lang == Language.JPEG) allowed = emptyList()
        // Keep one sheet under roughly 36 megapixels so it fits in app memory.
        val p = LayoutMath.paperMm(l)
        fun tooBig(d: Int) = !l.paper.roll && (p[0] / 25.4f * d) * (p[1] / 25.4f * d) > 36e6f
        if (allowed.isEmpty()) { while (tooBig(want) && want > 100) want /= 2; return want }
        val sorted = allowed.distinct().sorted()
        return sorted.lastOrNull { it <= want && !tooBig(it) } ?: sorted.first()
    }

    private fun jpeg(b: Bitmap): ByteArray = ByteArrayOutputStream(1 shl 20).also { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()

    private fun copy(f: File, out: java.io.OutputStream, onBytes: (Long) -> Unit) {
        val buf = ByteArray(32 * 1024); var total = 0L
        f.inputStream().use { i -> while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); total += n; onBytes(total) } }
    }

    /** Save the job to history, with a private copy of the source so it can be reprinted later. */
    private fun record(s: DocSession, p: PrinterProfile, l: LayoutConfig, r: PrintResult) {
        runCatching {
            val h = HistoryItem(title = s.title, kind = s.kind, printerId = p.id, printerName = p.name, sheets = r.sheets,
                copies = l.copies, ok = r.ok, message = r.message, layout = l.copy())
            val dir = File(app.filesDir, "jobs/${h.id}").apply { mkdirs() }
            h.files = s.files.mapIndexed { i, f -> File(dir, "$i.${f.extension}").also { f.copyTo(it, true) }.path }
            app.store.addHistory(h)
            val keep = app.store.history().take(KEEP_SOURCES).map { it.id }.toSet()
            File(app.filesDir, "jobs").listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
        }
    }

    companion object { const val KEEP_SOURCES = 25 }
}
