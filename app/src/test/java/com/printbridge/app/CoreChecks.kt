package com.printbridge.app

import com.printbridge.app.core.Duplex
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.core.Paper
import com.printbridge.app.core.ScaleMode
import com.printbridge.app.doc.Csv
import com.printbridge.app.doc.Docx
import com.printbridge.app.doc.Markdown
import com.printbridge.app.doc.Odf
import com.printbridge.app.doc.Pptx
import com.printbridge.app.doc.Rtf
import com.printbridge.app.doc.Xlsx
import com.printbridge.app.driver.CatalogEntry
import com.printbridge.app.driver.DeviceIdentity
import com.printbridge.app.encode.ArrayPage
import com.printbridge.app.encode.EscPosEncoder
import com.printbridge.app.encode.JobSpec
import com.printbridge.app.encode.PclEncoder
import com.printbridge.app.encode.PostScriptEncoder
import com.printbridge.app.encode.PwgEncoder
import com.printbridge.app.encode.UrfEncoder
import com.printbridge.app.layout.LayoutMath
import com.printbridge.app.net.IppRequest
import com.printbridge.app.net.IppResponse
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Checks for everything that does not need an Android device: encoders, IPP codec, converters,
 * layout geometry, driver matching. Plain functions so they run under JUnit (CoreChecksTest) or
 * straight from main().
 */
object CoreChecks {
    private fun check(cond: Boolean, what: String) { if (!cond) throw AssertionError(what) }
    private fun eq(a: Any?, b: Any?, what: String) { if (a != b) throw AssertionError("$what: expected <$b> but was <$a>") }

    /** A page with flat areas, a gradient and noise, so every run-length branch is exercised. */
    private fun testPage(w: Int, h: Int): ArrayPage {
        val px = IntArray(w * h)
        var seed = 12345
        for (y in 0 until h) for (x in 0 until w) {
            seed = seed * 1103515245 + 12345
            val v = when {
                y < h / 4 -> 0xFFFFFF
                y < h / 2 -> if (x % 7 < 3) 0x000000 else 0xFFFFFF
                y < 3 * h / 4 -> ((x * 255 / w) shl 16) or ((y * 255 / h) shl 8) or 0x40
                else -> (seed ushr 8) and 0xFFFFFF
            }
            px[y * w + x] = 0xFF000000.toInt() or v
        }
        return ArrayPage(w, h, px)
    }

    private fun spec(color: Boolean, sheets: Int = 1) = JobSpec(300, color, Paper.A4, 595f, 842f, sheets = sheets, duplex = Duplex.OFF)

    /** Independent decoder for the PWG/URF line coding, written from the PWG 5102.4 description. */
    private fun decodeRaster(d: DataInputStream, w: Int, h: Int, bpp: Int): ByteArray {
        val out = ByteArray(w * h * bpp)
        var y = 0
        while (y < h) {
            val repeat = d.readUnsignedByte() + 1
            val line = ByteArray(w * bpp)
            var x = 0
            while (x < w) {
                val c = d.readUnsignedByte()
                if (c <= 127) { val px = ByteArray(bpp); d.readFully(px); repeat(c + 1) { System.arraycopy(px, 0, line, x * bpp, bpp); x++ } }
                else { val n = 257 - c; d.readFully(line, x * bpp, n * bpp); x += n }
            }
            check(x == w, "line overrun at row $y")
            repeat(repeat) { System.arraycopy(line, 0, out, y * w * bpp, w * bpp); y++ }
        }
        return out
    }

    private fun expected(p: ArrayPage, color: Boolean): ByteArray {
        val bpp = if (color) 3 else 1
        val out = ByteArray(p.width * p.height * bpp)
        for (i in 0 until p.width * p.height) {
            val v = p.argb[i]; val r = (v shr 16) and 255; val g = (v shr 8) and 255; val b = v and 255
            if (color) { out[i * 3] = r.toByte(); out[i * 3 + 1] = g.toByte(); out[i * 3 + 2] = b.toByte() }
            else out[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        return out
    }

    fun pwgRoundTrip() {
        for (color in listOf(true, false)) for (w in listOf(1, 2, 127, 128, 129, 300)) {
            val page = testPage(w, 40)
            val bos = ByteArrayOutputStream()
            val e = PwgEncoder(); val s = spec(color)
            e.begin(bos, s); e.page(bos, page, s); e.end(bos, s)
            val b = bos.toByteArray()
            eq(String(b, 0, 4), "RaS2", "sync word")
            val h = ByteBuffer.wrap(b, 4, 1796).slice()
            eq(String(b, 4, 9), "PwgRaster", "MediaClass")
            eq(h.getInt(276), 300, "HWResolution"); eq(h.getInt(372), w, "cupsWidth"); eq(h.getInt(376), 40, "cupsHeight")
            eq(h.getInt(388), if (color) 24 else 8, "bitsPerPixel"); eq(h.getInt(392), w * (if (color) 3 else 1), "bytesPerLine")
            eq(h.getInt(400), if (color) 19 else 18, "colorSpace")
            val d = DataInputStream(ByteArrayInputStream(b, 1800, b.size - 1800))
            check(decodeRaster(d, w, 40, if (color) 3 else 1).contentEquals(expected(page, color)), "PWG pixels differ (w=$w color=$color)")
            eq(d.available(), 0, "trailing bytes")
        }
    }

    fun urfRoundTrip() {
        val page = testPage(200, 64)
        val bos = ByteArrayOutputStream()
        val e = UrfEncoder(); val s = spec(true, 2)
        e.begin(bos, s); e.page(bos, page, s); e.page(bos, page, s); e.end(bos, s)
        val b = bos.toByteArray()
        eq(String(b, 0, 7), "UNIRAST", "magic"); eq(ByteBuffer.wrap(b, 8, 4).int, 2, "page count")
        val d = DataInputStream(ByteArrayInputStream(b, 12, b.size - 12))
        repeat(2) {
            val h = ByteArray(32); d.readFully(h)
            eq(h[0].toInt(), 24, "bpp"); eq(ByteBuffer.wrap(h, 12, 4).int, 200, "width"); eq(ByteBuffer.wrap(h, 20, 4).int, 300, "dpi")
            check(decodeRaster(d, 200, 64, 3).contentEquals(expected(page, true)), "URF pixels differ")
        }
        eq(d.available(), 0, "trailing bytes")
    }

    /** Parse the PCL stream back: every raster row must unpack (PackBits) to at most the declared width. */
    fun pclStructure() {
        for (color in listOf(false, true)) {
            val page = testPage(600, 50)
            val bos = ByteArrayOutputStream()
            val e = PclEncoder(color); val s = JobSpec(300, color, Paper.A4, 595f, 842f, copies = 2, pjl = true)
            e.begin(bos, s); e.page(bos, page, s); e.end(bos, s)
            val b = bos.toByteArray()
            val text = String(b, Charsets.ISO_8859_1)
            check(text.startsWith("\u001B%-12345X@PJL"), "PJL header"); check(text.endsWith("\u001BE\u001B%-12345X"), "reset + UEL trailer")
            check(text.contains("\u001B&l2X"), "copies"); check(text.contains("\u001B&l26A"), "A4"); check(text.contains("\u001B*t300R"), "resolution")
            val width = 600 - 2 * 71
            check(text.contains("\u001B*r${width}s50T"), "raster size")
            var i = text.indexOf("\u001B*b2M") + 5
            var rows = 0
            val rowBytes = if (color) width * 3 else (width + 7) / 8
            while (text.startsWith("\u001B*b", i)) {
                val end = text.indexOf('W', i); val n = text.substring(i + 3, end).toInt(); i = end + 1
                var k = i; var unpacked = 0
                while (k < i + n) { val c = b[k].toInt(); if (c >= 0) { unpacked += c + 1; k += c + 2 } else { unpacked += 1 - c; k += 2 } }
                eq(k, i + n, "row $rows packbits length")
                check(if (color) unpacked == rowBytes else unpacked <= rowBytes, "row $rows unpacks to $unpacked, limit $rowBytes")
                i += n; rows++
            }
            eq(rows, 50, "raster rows"); check(text.startsWith("\u001B*rC\u000C", i), "end raster + form feed")
        }
    }

    fun escPosStructure() {
        val page = testPage(384, 300)
        val bos = ByteArrayOutputStream()
        val e = EscPosEncoder(); val s = JobSpec(203, false, Paper.ROLL58, 136f, 300f, cut = true)
        e.begin(bos, s); e.page(bos, page, s); e.end(bos, s)
        val b = bos.toByteArray()
        eq(b[0].toInt(), 27, "ESC"); eq(b[1].toInt().toChar(), '@', "init")
        var i = 2; var rows = 0
        while (b[i].toInt() == 0x1D && b[i + 1].toInt().toChar() == 'v') {
            val wBytes = (b[i + 4].toInt() and 255) or ((b[i + 5].toInt() and 255) shl 8)
            val h = (b[i + 6].toInt() and 255) or ((b[i + 7].toInt() and 255) shl 8)
            eq(wBytes, 48, "bytes per row"); rows += h; i += 8 + wBytes * h
        }
        eq(rows, 300, "rows"); eq(b.size - i, 3 + 4, "feed + cut trailer")
        // first quarter of the test page is white: no dots may be set there
        check((10 until 10 + 48 * 70).all { b[it].toInt() == 0 }, "white area printed dots")
    }

    fun postScript() {
        val bos = ByteArrayOutputStream()
        val data = ByteArray(1000) { (it * 7).toByte() } + ByteArray(8) + byteArrayOf(1, 2, 3)
        PostScriptEncoder.ascii85(data, bos)
        val enc = bos.toString("ISO-8859-1").replace("\n", "")
        check(enc.endsWith("~>"), "EOD marker")
        val out = ByteArrayOutputStream()
        var k = 0; val body = enc.dropLast(2)
        while (k < body.length) {
            if (body[k] == 'z') { out.write(ByteArray(4)); k++; continue }
            val n = Math.min(5, body.length - k)
            var v = 0L
            for (j in 0 until 5) v = v * 85 + (if (j < n) body[k + j].code - 33 else 84)
            for (j in 0 until n - 1) out.write(((v shr (24 - 8 * j)) and 255).toInt())
            k += n
        }
        check(out.toByteArray().contentEquals(data), "ASCII85 round trip")
        val ps = ByteArrayOutputStream()
        val s = JobSpec(300, true, Paper.A4, 595f, 842f, jpeg = { byteArrayOf(-1, -40, -1, -39) })
        val e = PostScriptEncoder(); e.begin(ps, s); e.page(ps, testPage(10, 10), s); e.end(ps, s)
        val t = ps.toString("ISO-8859-1")
        check(t.startsWith("%!PS-Adobe-3.0") && t.contains("/DCTDecode filter") && t.contains("showpage") && t.contains("%%EOF"), "PostScript skeleton")
    }

    fun ippCodec() {
        val req = IppRequest(IppRequest.PRINT_JOB).head("ipp://10.0.0.5:631/ipp/print")
            .str(IppRequest.MIME, "document-format", "application/pdf").group(IppRequest.JOB)
            .int(IppRequest.INTEGER, "copies", 3).str(IppRequest.KEYWORD, "sides", "two-sided-long-edge").bytes()
        eq(req[0].toInt(), 2, "version major"); eq(ByteBuffer.wrap(req, 2, 2).short.toInt(), 2, "operation"); eq(req.last().toInt(), 3, "end tag")
        // A response has the same wire layout as a request, so the parser can read our own bytes back.
        val r = IppResponse.parse(ByteArrayInputStream(req))
        eq(r.string("attributes-charset"), "utf-8", "charset"); eq(r.string("printer-uri"), "ipp://10.0.0.5:631/ipp/print", "uri")
        eq(r.ints("copies"), listOf(3), "copies"); eq(r.string("sides"), "two-sided-long-edge", "sides")
        val multi = IppRequest(IppRequest.GET_PRINTER_ATTRIBUTES).head("ipp://x/").str(IppRequest.KEYWORD, "requested-attributes", "a", "b", "c").bytes()
        eq(IppResponse.parse(ByteArrayInputStream(multi)).strings("requested-attributes"), listOf("a", "b", "c"), "multi-valued attribute")
    }

    fun layoutMath() {
        val c = LayoutConfig()
        val px = LayoutMath.sheetPx(c, 300)
        eq(px[0], 2480, "A4 width @300"); eq(px[1], 3508, "A4 height @300")
        eq(LayoutMath.sheetPx(c.copy(landscape = true), 300)[0], 3508, "landscape width")
        val cells = LayoutMath.cells(c, px[0], px[1], 300)
        eq(cells.size, 1, "1-up cells")
        check(Math.abs(cells[0].l - 6 / 25.4f * 300) < 0.01f, "left margin")
        val fit = LayoutMath.place(cells[0], 595f, 842f, c, 300)
        check(!fit.rotated && fit.l >= cells[0].l - 0.5f && fit.l + fit.w <= cells[0].r + 0.5f && fit.t + fit.h <= cells[0].b + 0.5f, "fit stays inside the margins")
        check(LayoutMath.place(cells[0], 842f, 595f, c, 300).rotated, "landscape source auto-rotates onto portrait sheet")
        check(!LayoutMath.place(cells[0], 842f, 595f, c.copy(autoRotate = false), 300).rotated, "auto-rotate off")
        val fill = LayoutMath.place(cells[0], 500f, 500f, c.copy(scaleMode = ScaleMode.FILL), 300)
        check(fill.w >= cells[0].w - 0.5f && fill.h >= cells[0].h - 0.5f, "fill covers the cell")
        val actual = LayoutMath.place(cells[0], 72f, 144f, c.copy(scaleMode = ScaleMode.ACTUAL), 300)
        check(Math.abs(actual.w - 300f) < 0.01f && Math.abs(actual.h - 600f) < 0.01f, "actual size: 1 inch = dpi pixels")
        val half = LayoutMath.place(cells[0], 595f, 842f, c.copy(scaleMode = ScaleMode.CUSTOM, scalePct = 50), 300)
        check(Math.abs(half.w - fit.w / 2) < 0.5f, "custom 50%")
        for ((n, cols, rows) in listOf(Triple(2, 1, 2), Triple(4, 2, 2), Triple(6, 2, 3), Triple(9, 3, 3))) {
            val g = LayoutMath.cells(c.copy(nUp = n), px[0], px[1], 300)
            eq(g.size, n, "$n-up cell count"); eq(LayoutMath.grid(n, false).toList(), listOf(cols, rows), "$n-up grid")
            for (a in g.indices) for (b in a + 1 until g.size) check(g[a].r <= g[b].l + 0.01f || g[b].r <= g[a].l + 0.01f || g[a].b <= g[b].t + 0.01f || g[b].b <= g[a].t + 0.01f, "cells overlap")
        }
        eq(LayoutMath.parseRange("", 5), listOf(0, 1, 2, 3, 4), "blank range"); eq(LayoutMath.parseRange("1-3, 5", 6), listOf(0, 1, 2, 4), "range list")
        eq(LayoutMath.parseRange("4-", 6), listOf(3, 4, 5), "open range"); eq(LayoutMath.parseRange("3-1", 6), listOf(2, 1, 0), "reverse range")
        eq(LayoutMath.parseRange("9,0,x", 6), emptyList<Int>(), "out of range")
        eq(LayoutMath.sheetCount(7, c.copy(nUp = 4)), 2, "sheet count")
        val roll = LayoutConfig(paper = Paper.ROLL80, marginL = 0f, marginR = 0f, marginT = 1f, marginB = 1f)
        val rp = LayoutMath.sheetPx(roll, 203, 2f, 576)
        eq(rp[0], 576, "roll width is the head width"); check(rp[1] in 1150..1175, "roll height follows content aspect, got ${rp[1]}")
        val m = c.copy(marginL = 1f); LayoutMath.clampMargins(m, floatArrayOf(4.2f, 4.2f, 4.2f, 4.2f)); eq(m.marginL, 4.2f, "margin clamp"); eq(m.marginT, 6f, "margin above minimum kept")
    }

    fun driverMatching() {
        // org.json only exists on a device, so the catalog index is read with the small parser below.
        @Suppress("UNCHECKED_CAST")
        val drivers = (Json(File(root(), "driver-catalog/index.json").readText()).value() as Map<String, Any?>)["drivers"] as List<Map<String, Any?>>
        val entries = drivers.map { d ->
            val m = d["match"] as Map<*, *>
            fun s(k: String) = m[k] as String? ?: ""
            CatalogEntry(d["id"] as String, d["name"] as String, (d["version"] as Double).toInt(), d["url"] as String, d["sha256"] as String,
                s("mfg"), s("mdl"), s("cmd"), (d["priority"] as Double).toInt())
        }
        eq(entries.size, 14, "catalog size")
        for (e in entries) eq(com.printbridge.app.driver.DriverRepository.sha256(File(root(), "driver-catalog/" + e.url).readBytes()), e.sha256, "checksum of ${e.id}")
        fun best(raw: String) = entries.map { it to it.score(DeviceIdentity.parse1284(raw)) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first?.id
        eq(best("MFG:Hewlett-Packard;MDL:HP LaserJet P2055dn;CMD:PCL,PJL,POSTSCRIPT;CLS:PRINTER;"), "hp-laserjet-pcl5", "HP LaserJet")
        eq(best("MFG:HP;MDL:HP Color LaserJet M254;CMD:PCL5C,PCL,PJL;"), "generic-pcl5-color", "colour LaserJet must not get the mono pack")
        eq(best("MFG:Brother;MDL:HL-L2350DW series;CMD:PJL,PCL,PCLXL,URF;"), "brother-laser-pcl5", "Brother laser")
        eq(best("MFG:EPSON;MDL:TM-T88V;CMD:ESC/POS;"), "epson-tm-80", "Epson TM")
        eq(best("MFG:Xprinter;MDL:XP-58IIH;CMD:ESC/POS;"), "generic-escpos-58", "58 mm receipt printer")
        eq(best("MFG:EPSON;MDL:L3250 Series;CMD:ESCPL2,BDC,D4,D4PX,ESCPR1,END4,GENEP;CLS:PRINTER;"), "generic-escp2", "Epson L3250 over USB")
        eq(best("MFG:Canon;MDL:TS8300 series;CMD:URF,PWGRaster,JPEG;"), "generic-pwg", "IPP Everywhere inkjet")
        eq(best("MFG:Kyocera;MDL:ECOSYS M2040dn;CMD:PCLXL,KPDL,PDF;"), "generic-pdf", "PDF beats PostScript")
        eq(best("MFG:Canon;MDL:LBP2900;CMD:CAPT;"), null, "host-based printer has no driver")
        eq(best("MFG:HP;MDL:DeskJet 2130;CMD:PCL3GUI,PJL;"), null, "PCL3GUI is not PCL 5")
        val id = DeviceIdentity.parse1284("MANUFACTURER:Samsung;MODEL:ML-1670 Series;COMMAND SET:SPL,FWV;")
        eq(id.mfg, "Samsung", "long-form keys"); eq(id.cmd, listOf("SPL", "FWV"), "command set")
        eq(DeviceIdentity.fromProduct("\"HP LaserJet 4250\"").mdl, "LaserJet 4250", "PJL INFO ID split")
    }

    /** Minimal JSON reader for the checks (objects, arrays, strings, numbers, literals). */
    private class Json(val t: String) {
        var i = 0
        private fun ws() { while (i < t.length && t[i].isWhitespace()) i++ }
        fun value(): Any? {
            ws()
            return when (t[i]) {
                '{' -> { i++; val m = LinkedHashMap<String, Any?>(); ws(); if (t[i] == '}') { i++; return m }
                    while (true) { ws(); val k = value() as String; ws(); i++; m[k] = value(); ws(); if (t[i++] == '}') return m } }
                '[' -> { i++; val l = ArrayList<Any?>(); ws(); if (t[i] == ']') { i++; return l }
                    while (true) { l.add(value()); ws(); if (t[i++] == ']') return l } }
                '"' -> { i++; val sb = StringBuilder()
                    while (t[i] != '"') { if (t[i] == '\\') { i++; sb.append(when (t[i]) { 'n' -> '\n'; 't' -> '\t'; else -> t[i] }) } else sb.append(t[i]); i++ }
                    i++; sb.toString() }
                else -> { val s = i; while (i < t.length && t[i] !in ",}] \n\r\t") i++
                    when (val w = t.substring(s, i)) { "true" -> true; "false" -> false; "null" -> null; else -> w.toDouble() } }
            }
        }
    }

    private fun root(): File { var d = File("").absoluteFile; while (!File(d, "driver-catalog").exists()) d = d.parentFile ?: error("run inside the project"); return d }

    private fun zip(vararg parts: Pair<String, String>): File {
        val f = File.createTempFile("printbridge", ".zip"); f.deleteOnExit()
        ZipOutputStream(f.outputStream()).use { z -> for ((n, c) in parts) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return f
    }

    fun converters() {
        val md = Markdown.body("# Title\n\nSome **bold**, *italic* and `a<b` code with [link](http://x.y/z).\n\n- one\n- two\n  1. nested\n- three\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\n```\nx < y\n```\n> quote\n\n---\n")
        for (frag in listOf("<h1>Title</h1>", "<b>bold</b>", "<i>italic</i>", "<code>a&lt;b</code>", "<a href=\"http://x.y/z\">link</a>",
            "<ul><li>one</li><li>two<ol><li>nested</li></ol></li><li>three</li></ul>", "<th>A</th>", "<td>2</td>", "<pre><code>x &lt; y\n</code></pre>", "<blockquote><p>quote</p>", "<hr>"))
            check(md.contains(frag), "markdown is missing $frag in:\n$md")
        check(!Markdown.body("<script>alert(1)</script>").contains("<script"), "raw HTML in Markdown must be escaped")

        val csv = Csv.toHtml("name,qty\n\"Widget, large\",3\n\"say \"\"hi\"\"\",4\n")
        check(csv.contains("<th>name</th>") && csv.contains("<td>Widget, large</td>") && csv.contains("<td>say &quot;hi&quot;</td>"), "csv quoting")
        val rtf = Rtf.toHtml("{\\rtf1\\ansi{\\fonttbl{\\f0 Arial;}}\\f0 Hello \\b world\\b0\\par caf\\'e9 \\u8364?\\par}")
        check(rtf.contains("<p>Hello world</p>") && rtf.contains("café €") && !rtf.contains("Arial"), "rtf text: $rtf")

        val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\""
        val docx = zip(
            "word/styles.xml" to "<w:styles $w><w:style w:type=\"paragraph\" w:styleId=\"H1x\"><w:name w:val=\"heading 1\"/></w:style></w:styles>",
            "word/numbering.xml" to "<w:numbering $w><w:abstractNum w:abstractNumId=\"0\"><w:lvl w:ilvl=\"0\"><w:numFmt w:val=\"decimal\"/></w:lvl></w:abstractNum><w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num></w:numbering>",
            "word/_rels/document.xml.rels" to "<Relationships><Relationship Id=\"rId5\" Target=\"https://example.org/\" TargetMode=\"External\"/></Relationships>",
            "word/document.xml" to "<w:document $w><w:body>" +
                "<w:p><w:pPr><w:pStyle w:val=\"H1x\"/></w:pPr><w:r><w:t>Report</w:t></w:r></w:p>" +
                "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:rPr><w:b/><w:color w:val=\"FF0000\"/><w:sz w:val=\"28\"/></w:rPr><w:t>Bold red</w:t></w:r><w:r><w:rPr><w:b w:val=\"0\"/></w:rPr><w:t xml:space=\"preserve\"> plain &amp; safe</w:t></w:r>" +
                "<w:hyperlink r:id=\"rId5\"><w:r><w:t>site</w:t></w:r></w:hyperlink></w:p>" +
                "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>first</w:t></w:r></w:p>" +
                "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>second</w:t></w:r></w:p>" +
                "<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>" +
                "<w:tbl><w:tr><w:tc><w:tcPr><w:gridSpan w:val=\"2\"/></w:tcPr><w:p><w:r><w:t>wide</w:t></w:r></w:p></w:tc></w:tr><w:tr><w:tc><w:p><w:r><w:t>a</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>b</w:t></w:r></w:p></w:tc></w:tr></w:tbl>" +
                "</w:body></w:document>")
        val dh = Docx.toHtml(docx)
        for (frag in listOf("<h1>Report</h1>", "text-align:center", "<b><span style=\"color:#FF0000;font-size:14.0pt;\">Bold red</span></b>", " plain &amp; safe",
            "<a href=\"https://example.org/\">site</a>", "1.&nbsp;first", "2.&nbsp;second", "class=\"pb\"", "<td colspan=\"2\"><p>wide</p>", "<td><p>b</p>"))
            check(dh.contains(frag), "docx is missing $frag in:\n${dh.substringAfter("<body>")}")

        val xlsx = zip(
            "xl/workbook.xml" to "<workbook xmlns:r=\"r\"><sheets><sheet name=\"Stock &amp; Co\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"rId1\" Target=\"worksheets/sheet1.xml\"/></Relationships>",
            "xl/sharedStrings.xml" to "<sst><si><t>Item</t></si><si><r><t>Rich</t></r><r><t> text</t></r></si></sst>",
            "xl/styles.xml" to "<styleSheet><cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"14\"/></cellXfs></styleSheet>",
            "xl/worksheets/sheet1.xml" to "<worksheet><sheetData><row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"C1\" t=\"s\"><v>1</v></c></row>" +
                "<row r=\"2\"><c r=\"A2\"><v>42</v></c><c r=\"B2\"><v>3.14159</v></c><c r=\"C2\" s=\"1\"><v>45658</v></c><c r=\"D2\" t=\"b\"><v>1</v></c></row></sheetData></worksheet>")
        val xh = Xlsx.toHtml(xlsx)
        for (frag in listOf("<h3>Stock &amp; Co</h3>", "<td>Item</td><td></td><td>Rich text</td>", "<td>42</td><td>3.14159</td><td>2025-01-01</td><td>TRUE</td>"))
            check(xh.contains(frag), "xlsx is missing $frag in:\n${xh.substringAfter("<body>")}")

        val pptx = zip(
            "ppt/presentation.xml" to "<p:presentation xmlns:p=\"p\" xmlns:r=\"r\"><p:sldIdLst><p:sldId id=\"256\" r:id=\"rId2\"/></p:sldIdLst></p:presentation>",
            "ppt/_rels/presentation.xml.rels" to "<Relationships><Relationship Id=\"rId2\" Target=\"slides/slide1.xml\"/></Relationships>",
            "ppt/slides/slide1.xml" to "<p:sld xmlns:p=\"p\" xmlns:a=\"a\"><p:cSld><p:spTree>" +
                "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"title\"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>Roadmap</a:t></a:r></a:p></p:txBody></p:sp>" +
                "<p:sp><p:nvSpPr><p:nvPr><p:ph type=\"body\"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:pPr lvl=\"1\"/><a:r><a:rPr b=\"1\"/><a:t>Point</a:t></a:r></a:p></p:txBody></p:sp>" +
                "</p:spTree></p:cSld></p:sld>")
        val ph = Pptx.toHtml(pptx)
        check(ph.contains("<h2>Roadmap</h2>") && ph.contains("margin-left:1.4em\"><b>Point</b>") && ph.contains("Slide 1"), "pptx: ${ph.substringAfter("<body>")}")

        val odt = zip("content.xml" to "<office:document-content xmlns:office=\"o\" xmlns:text=\"t\" xmlns:style=\"s\" xmlns:fo=\"f\"><office:automatic-styles><style:style style:name=\"T1\"><style:text-properties fo:font-weight=\"bold\"/></style:style></office:automatic-styles>" +
            "<office:body><office:text><text:h text:outline-level=\"2\">Head</text:h><text:p>Hi <text:span text:style-name=\"T1\">there</text:span></text:p><text:list><text:list-item><text:p>item</text:p></text:list-item></text:list></office:text></office:body></office:document-content>")
        val oh = Odf.toHtml(odt)
        check(oh.contains("<h2>Head</h2>") && oh.contains("<p>Hi <b>there</b></p>") && oh.contains("<ul><li><p>item</p>"), "odt: ${oh.substringAfter("<body>")}")
    }

    val all: List<Pair<String, () -> Unit>> = listOf(
        "PWG raster round trip" to ::pwgRoundTrip, "Apple raster round trip" to ::urfRoundTrip, "PCL 5 stream structure" to ::pclStructure,
        "ESC/POS stream structure" to ::escPosStructure, "PostScript / ASCII85" to ::postScript, "IPP encode/decode" to ::ippCodec,
        "Layout geometry" to ::layoutMath, "Driver matching" to ::driverMatching, "Document converters" to ::converters)

    @JvmStatic
    fun main(args: Array<String>) {
        var failed = 0
        for ((name, fn) in all) {
            try { fn(); println("PASS  $name") } catch (t: Throwable) { failed++; println("FAIL  $name\n      ${t.message ?: t}") }
        }
        println(if (failed == 0) "All ${all.size} checks passed" else "$failed of ${all.size} checks failed")
        if (failed > 0) System.exit(1)
    }
}
