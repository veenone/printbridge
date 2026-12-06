package com.printbridge.app.doc

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.util.Base64
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Office Open XML / OpenDocument to HTML, written against the file formats directly (no third-party
 * libraries). The goal is faithful content and structure for printing: text, emphasis, headings,
 * lists, tables, images, page breaks. Exact desktop-Office pagination is not reproduced.
 */
class Pkg(file: File) : Closeable {
    private val zip = ZipFile(file)

    fun has(name: String): Boolean = zip.getEntry(name) != null
    fun names(): List<String> = zip.entries().toList().map { it.name }

    fun bytes(name: String): ByteArray? {
        val e = zip.getEntry(name) ?: return null
        if (e.size > 48L * 1024 * 1024) return null
        return zip.getInputStream(e).use { it.readBytes() }
    }

    fun xml(name: String): Element? {
        val b = bytes(name) ?: return null
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = false
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { f.isExpandEntityReferences = false }
        return f.newDocumentBuilder().parse(ByteArrayInputStream(b)).documentElement
    }

    /** Relationship id -> absolute part name, for the part at `part` (e.g. "word/document.xml"). */
    fun rels(part: String): Map<String, String> {
        val dir = part.substringBeforeLast('/', "")
        val file = part.substringAfterLast('/')
        val root = xml((if (dir.isEmpty()) "" else "$dir/") + "_rels/$file.rels") ?: return emptyMap()
        val map = HashMap<String, String>()
        for (r in root.kids("Relationship")) {
            val target = r.getAttribute("Target")
            map[r.getAttribute("Id")] = if (r.getAttribute("TargetMode") == "External") target else resolve(dir, target)
        }
        return map
    }

    fun image(name: String?, style: String = ""): String {
        if (name == null) return ""
        val mime = when (name.substringAfterLast('.').lowercase()) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"
            "bmp" -> "image/bmp"; "webp" -> "image/webp"; "svg" -> "image/svg+xml"
            else -> return ""
        }
        val b = bytes(name) ?: return ""
        return "<img style=\"$style\" src=\"data:$mime;base64,${Base64.getEncoder().encodeToString(b)}\">"
    }

    override fun close() = zip.close()

    companion object {
        fun resolve(dir: String, target: String): String {
            if (target.startsWith("/")) return target.substring(1)
            val parts = ArrayList<String>(dir.split('/').filter { it.isNotEmpty() })
            for (seg in target.split('/')) when (seg) {
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                ".", "" -> {}
                else -> parts.add(seg)
            }
            return parts.joinToString("/")
        }
    }
}

internal fun Node.kids(): List<Element> {
    val out = ArrayList<Element>()
    var n = firstChild
    while (n != null) { if (n is Element) out.add(n); n = n.nextSibling }
    return out
}
internal fun Node.kids(name: String): List<Element> = kids().filter { it.tagName == name }
internal fun Node.kid(name: String): Element? = kids().firstOrNull { it.tagName == name }
internal fun Element.deep(name: String): List<Element> {
    val l = getElementsByTagName(name)
    return (0 until l.length).map { l.item(it) as Element }
}

object Docx {
    fun toHtml(file: File): String = Pkg(file).use { Converter(it).html() }

    private class Converter(val pkg: Pkg) {
        val rels = pkg.rels("word/document.xml")
        val headings = HashMap<String, Int>()
        val numFmt = HashMap<String, String>()
        val counters = HashMap<String, Int>()

        init {
            pkg.xml("word/styles.xml")?.kids("w:style")?.forEach { s ->
                val name = s.kid("w:name")?.getAttribute("w:val")?.lowercase() ?: ""
                val id = s.getAttribute("w:styleId")
                val m = Regex("heading (\\d)").find(name)
                when {
                    m != null -> headings[id] = m.groupValues[1].toInt().coerceIn(1, 6)
                    name == "title" -> headings[id] = 1
                    name == "subtitle" -> headings[id] = 2
                }
            }
            pkg.xml("word/numbering.xml")?.let { root ->
                val abs = HashMap<String, Element>()
                root.kids("w:abstractNum").forEach { abs[it.getAttribute("w:abstractNumId")] = it }
                root.kids("w:num").forEach { num ->
                    val a = abs[num.kid("w:abstractNumId")?.getAttribute("w:val")] ?: return@forEach
                    a.kids("w:lvl").forEach { lvl ->
                        numFmt[num.getAttribute("w:numId") + ":" + lvl.getAttribute("w:ilvl")] = lvl.kid("w:numFmt")?.getAttribute("w:val") ?: "bullet"
                    }
                }
            }
        }

        fun html(): String {
            val body = pkg.xml("word/document.xml")?.kid("w:body") ?: return Html.page("<p class=\"note\">Empty document</p>")
            val sb = StringBuilder()
            blocks(body, sb)
            return Html.page(sb)
        }

        fun blocks(parent: Element, sb: StringBuilder) {
            for (e in parent.kids()) when (e.tagName) {
                "w:p" -> para(e, sb)
                "w:tbl" -> table(e, sb)
                "w:sdt" -> e.kid("w:sdtContent")?.let { blocks(it, sb) }
                "w:customXml", "w:ins", "w:smartTag" -> blocks(e, sb)
            }
        }

        fun on(props: Element?, name: String): Boolean {
            val e = props?.kid(name) ?: return false
            val v = e.getAttribute("w:val")
            return v != "0" && v != "false" && v != "none"
        }

        fun para(p: Element, sb: StringBuilder) {
            val pPr = p.kid("w:pPr")
            if (on(pPr, "w:pageBreakBefore")) sb.append("<div class=\"pb\"></div>")
            val inner = StringBuilder()
            runs(p, inner)
            val style = pPr?.kid("w:pStyle")?.getAttribute("w:val") ?: ""
            val level = headings[style] ?: Regex("(?i)^heading\\s*(\\d)$").find(style)?.groupValues?.get(1)?.toInt()?.coerceIn(1, 6)
            val align = when (pPr?.kid("w:jc")?.getAttribute("w:val")) { "center" -> "center"; "right", "end" -> "right"; "both" -> "justify"; else -> "" }
            val css = if (align.isEmpty()) "" else " style=\"text-align:$align\""
            val numPr = pPr?.kid("w:numPr")
            when {
                level != null -> sb.append("<h$level$css>").append(inner).append("</h$level>\n")
                numPr != null && numPr.kid("w:numId")?.getAttribute("w:val") != "0" -> {
                    val id = numPr.kid("w:numId")?.getAttribute("w:val") ?: "0"
                    val lvl = numPr.kid("w:ilvl")?.getAttribute("w:val")?.toIntOrNull() ?: 0
                    val fmt = numFmt["$id:$lvl"] ?: "bullet"
                    val n = (counters["$id:$lvl"] ?: 0) + 1
                    counters["$id:$lvl"] = n
                    counters.keys.filter { it.startsWith("$id:") && (it.substringAfter(':').toIntOrNull() ?: 0) > lvl }.forEach { counters.remove(it) }
                    val mark = when (fmt) {
                        "bullet", "none" -> "•"
                        "lowerLetter" -> ('a' + (n - 1) % 26) + "."
                        "upperLetter" -> ('A' + (n - 1) % 26) + "."
                        "lowerRoman" -> roman(n).lowercase() + "."
                        "upperRoman" -> roman(n) + "."
                        else -> "$n."
                    }
                    sb.append("<div class=\"li\" style=\"margin-left:${(lvl + 1) * 1.4}em;text-indent:-1.2em\">$mark&nbsp;").append(inner).append("</div>\n")
                }
                else -> sb.append("<p$css>").append(if (inner.isEmpty()) "&nbsp;" else inner).append("</p>\n")
            }
        }

        fun roman(n: Int): String {
            val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
            val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
            var x = n; val sb = StringBuilder()
            for (i in v.indices) while (x >= v[i]) { sb.append(s[i]); x -= v[i] }
            return sb.toString()
        }

        fun runs(parent: Element, sb: StringBuilder) {
            for (e in parent.kids()) when (e.tagName) {
                "w:r" -> run(e, sb)
                "w:hyperlink" -> {
                    val href = rels[e.getAttribute("r:id")]
                    if (href != null) sb.append("<a href=\"").append(Html.esc(href)).append("\">")
                    runs(e, sb)
                    if (href != null) sb.append("</a>")
                }
                "w:ins", "w:smartTag", "w:fldSimple", "w:customXml" -> runs(e, sb)
                "w:sdt" -> e.kid("w:sdtContent")?.let { runs(it, sb) }
            }
        }

        fun run(r: Element, sb: StringBuilder) {
            val pr = r.kid("w:rPr")
            val open = StringBuilder(); val close = StringBuilder()
            fun wrap(tag: String) { open.append("<$tag>"); close.insert(0, "</$tag>") }
            if (on(pr, "w:b")) wrap("b")
            if (on(pr, "w:i")) wrap("i")
            if (on(pr, "w:u")) wrap("u")
            if (on(pr, "w:strike")) wrap("s")
            when (pr?.kid("w:vertAlign")?.getAttribute("w:val")) { "superscript" -> wrap("sup"); "subscript" -> wrap("sub") }
            val css = StringBuilder()
            pr?.kid("w:color")?.getAttribute("w:val")?.let { if (it.matches(Regex("[0-9A-Fa-f]{6}"))) css.append("color:#$it;") }
            pr?.kid("w:sz")?.getAttribute("w:val")?.toFloatOrNull()?.let { css.append("font-size:${it / 2}pt;") }
            pr?.kid("w:highlight")?.getAttribute("w:val")?.let { if (it != "none") css.append("background:${if (it.startsWith("dark")) it.substring(4).lowercase() else it};") }
            if (css.isNotEmpty()) { open.append("<span style=\"$css\">"); close.insert(0, "</span>") }
            val inner = StringBuilder()
            for (c in r.kids()) when (c.tagName) {
                "w:t" -> inner.append(Html.esc(c.textContent))
                "w:tab" -> inner.append("&emsp;")
                "w:br" -> inner.append(if (c.getAttribute("w:type") == "page") "<div class=\"pb\"></div>" else "<br>")
                "w:noBreakHyphen" -> inner.append('‑')
                "w:drawing" -> {
                    val blip = c.deep("a:blip").firstOrNull()
                    val ext = c.deep("wp:extent").firstOrNull()
                    val w = ext?.getAttribute("cx")?.toLongOrNull()?.let { it / 9525 }
                    inner.append(pkg.image(rels[blip?.getAttribute("r:embed")], if (w != null) "width:${w}px" else ""))
                }
                "w:pict" -> c.deep("v:imagedata").firstOrNull()?.let { inner.append(pkg.image(rels[it.getAttribute("r:id")])) }
            }
            if (inner.isNotEmpty()) sb.append(open).append(inner).append(close)
        }

        fun table(t: Element, sb: StringBuilder) {
            sb.append("<table>")
            for (tr in t.kids("w:tr")) {
                sb.append("<tr>")
                for (tc in tr.kids("w:tc")) {
                    val pr = tc.kid("w:tcPr")
                    val span = pr?.kid("w:gridSpan")?.getAttribute("w:val")?.toIntOrNull() ?: 1
                    val shade = pr?.kid("w:shd")?.getAttribute("w:fill")?.takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }
                    sb.append("<td").append(if (span > 1) " colspan=\"$span\"" else "").append(if (shade != null) " style=\"background:#$shade\"" else "").append(">")
                    blocks(tc, sb)
                    sb.append("</td>")
                }
                sb.append("</tr>\n")
            }
            sb.append("</table>\n")
        }
    }
}

object Xlsx {
    private const val MAX_ROWS = 4000
    private const val MAX_COLS = 60

    fun toHtml(file: File): String = Pkg(file).use { pkg ->
        val shared = ArrayList<String>()
        pkg.xml("xl/sharedStrings.xml")?.kids("si")?.forEach { si ->
            val sb = StringBuilder()
            si.kid("t")?.let { sb.append(it.textContent) }
            si.kids("r").forEach { r -> r.kid("t")?.let { sb.append(it.textContent) } }
            shared.add(sb.toString())
        }
        val dateXf = ArrayList<Boolean>()
        pkg.xml("xl/styles.xml")?.let { st ->
            val custom = HashMap<Int, Boolean>()
            st.kid("numFmts")?.kids("numFmt")?.forEach { f ->
                val code = f.getAttribute("formatCode").replace(Regex("\"[^\"]*\"|\\[[^]]*]"), "").lowercase()
                custom[f.getAttribute("numFmtId").toIntOrNull() ?: -1] = code.any { it in "ydh" } || code.contains("mm")
            }
            st.kid("cellXfs")?.kids("xf")?.forEach { xf ->
                val id = xf.getAttribute("numFmtId").toIntOrNull() ?: 0
                dateXf.add(id in 14..22 || id in 45..47 || custom[id] == true)
            }
        }
        val rels = pkg.rels("xl/workbook.xml")
        val sb = StringBuilder()
        val sheets = pkg.xml("xl/workbook.xml")?.kid("sheets")?.kids("sheet") ?: emptyList()
        sheets.forEachIndexed { idx, sh ->
            val part = rels[sh.getAttribute("r:id")] ?: return@forEachIndexed
            val data = pkg.xml(part)?.kid("sheetData") ?: return@forEachIndexed
            if (idx > 0) sb.append("<div class=\"pb\"></div>")
            sb.append("<h3>").append(Html.esc(sh.getAttribute("name"))).append("</h3><table>")
            var count = 0
            var expected = 1
            for (row in data.kids("row")) {
                if (++count > MAX_ROWS) { sb.append("<tr><td class=\"note\">Sheet truncated at $MAX_ROWS rows</td></tr>"); break }
                val rn = row.getAttribute("r").toIntOrNull() ?: expected
                if (rn > expected && rn - expected < 20) repeat(rn - expected) { sb.append("<tr><td>&nbsp;</td></tr>") }
                expected = rn + 1
                sb.append("<tr>")
                var col = 0
                for (c in row.kids("c")) {
                    val target = colIndex(c.getAttribute("r")).let { if (it < 0) col else it }
                    if (target >= MAX_COLS) break
                    while (col < target) { sb.append("<td></td>"); col++ }
                    sb.append("<td>").append(Html.esc(cell(c, shared, dateXf))).append("</td>"); col++
                }
                sb.append("</tr>\n")
            }
            sb.append("</table>")
        }
        Html.page(sb.ifEmpty { "<p class=\"note\">Empty workbook</p>" })
    }

    private fun colIndex(ref: String): Int {
        var n = 0; var any = false
        for (ch in ref) { if (ch in 'A'..'Z') { n = n * 26 + (ch - 'A' + 1); any = true } else break }
        return if (any) n - 1 else -1
    }

    private fun cell(c: Element, shared: List<String>, dateXf: List<Boolean>): String {
        val v = c.kid("v")?.textContent ?: ""
        return when (c.getAttribute("t")) {
            "s" -> shared.getOrElse(v.toIntOrNull() ?: -1) { "" }
            "inlineStr" -> c.kid("is")?.textContent ?: ""
            "b" -> if (v == "1") "TRUE" else "FALSE"
            "str", "e" -> v
            else -> {
                val d = v.toDoubleOrNull() ?: return v
                val style = c.getAttribute("s").toIntOrNull() ?: -1
                if (dateXf.getOrElse(style) { false }) serialDate(d) else number(d)
            }
        }
    }

    internal fun number(d: Double): String =
        if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong().toString()
        else java.math.BigDecimal(d).round(java.math.MathContext(10)).stripTrailingZeros().toPlainString()

    /** Excel serial (1900 date system) to ISO text. */
    internal fun serialDate(d: Double): String {
        val days = Math.floor(d).toLong()
        val secs = Math.round((d - days) * 86400)
        val cal = java.util.GregorianCalendar(java.util.TimeZone.getTimeZone("UTC"))
        cal.clear(); cal.set(1899, 11, 30)
        cal.add(java.util.Calendar.DAY_OF_YEAR, days.toInt())
        val date = "%04d-%02d-%02d".format(cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH))
        val time = "%02d:%02d".format(secs / 3600, secs % 3600 / 60)
        return when { days == 0L -> time; secs == 0L -> date; else -> "$date $time" }
    }
}

object Pptx {
    fun toHtml(file: File): String = Pkg(file).use { pkg ->
        val rels = pkg.rels("ppt/presentation.xml")
        var slides = pkg.xml("ppt/presentation.xml")?.kid("p:sldIdLst")?.kids("p:sldId")?.mapNotNull { rels[it.getAttribute("r:id")] } ?: emptyList()
        if (slides.isEmpty()) slides = pkg.names().filter { it.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
            .sortedBy { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val sb = StringBuilder()
        slides.forEachIndexed { i, part ->
            val root = pkg.xml(part) ?: return@forEachIndexed
            val srel = pkg.rels(part)
            sb.append("<div class=\"slide\"><div class=\"note\">Slide ${i + 1}</div>")
            val tree = root.kid("p:cSld")?.kid("p:spTree")
            if (tree != null) shapes(tree, pkg, srel, sb)
            sb.append("</div>\n")
        }
        Html.page(sb.ifEmpty { "<p class=\"note\">Empty presentation</p>" })
    }

    private fun shapes(parent: Element, pkg: Pkg, rels: Map<String, String>, sb: StringBuilder) {
        for (e in parent.kids()) when (e.tagName) {
            "p:sp" -> {
                val type = e.kid("p:nvSpPr")?.kid("p:nvPr")?.kid("p:ph")?.getAttribute("type") ?: ""
                val title = type == "title" || type == "ctrTitle"
                e.kid("p:txBody")?.kids("a:p")?.forEach { p -> text(p, if (title) "h2" else if (type == "subTitle") "h3" else "", sb) }
            }
            "p:pic" -> e.deep("a:blip").firstOrNull()?.let { sb.append("<p>").append(pkg.image(rels[it.getAttribute("r:embed")], "max-height:45vh")).append("</p>") }
            "p:grpSp" -> shapes(e, pkg, rels, sb)
            "p:graphicFrame" -> e.deep("a:tbl").firstOrNull()?.let { tbl ->
                sb.append("<table>")
                tbl.kids("a:tr").forEach { tr ->
                    sb.append("<tr>")
                    tr.kids("a:tc").forEach { tc -> sb.append("<td>"); tc.kid("a:txBody")?.kids("a:p")?.forEach { text(it, "", sb) }; sb.append("</td>") }
                    sb.append("</tr>")
                }
                sb.append("</table>")
            }
        }
    }

    private fun text(p: Element, tag: String, sb: StringBuilder) {
        val inner = StringBuilder()
        for (r in p.kids()) when (r.tagName) {
            "a:r", "a:fld" -> {
                val pr = r.kid("a:rPr")
                val b = pr?.getAttribute("b") == "1"; val i = pr?.getAttribute("i") == "1"
                if (b) inner.append("<b>"); if (i) inner.append("<i>")
                inner.append(Html.esc(r.kid("a:t")?.textContent ?: ""))
                if (i) inner.append("</i>"); if (b) inner.append("</b>")
            }
            "a:br" -> inner.append("<br>")
        }
        if (inner.isEmpty()) return
        val lvl = p.kid("a:pPr")?.getAttribute("lvl")?.toIntOrNull() ?: 0
        if (tag.isNotEmpty()) sb.append("<$tag>").append(inner).append("</$tag>")
        else sb.append("<div class=\"li\" style=\"margin-left:${lvl * 1.4}em\">").append(inner).append("</div>")
    }
}

/** OpenDocument text (.odt) and spreadsheet (.ods). */
object Odf {
    fun toHtml(file: File): String = Pkg(file).use { pkg ->
        val root = pkg.xml("content.xml") ?: return@use Html.page("<p class=\"note\">Empty document</p>")
        val bold = HashSet<String>(); val italic = HashSet<String>()
        root.kid("office:automatic-styles")?.kids("style:style")?.forEach { s ->
            val tp = s.kid("style:text-properties") ?: return@forEach
            if (tp.getAttribute("fo:font-weight") == "bold") bold.add(s.getAttribute("style:name"))
            if (tp.getAttribute("fo:font-style") == "italic") italic.add(s.getAttribute("style:name"))
        }
        val sb = StringBuilder()
        fun inline(e: Node, out: StringBuilder) {
            var n = e.firstChild
            while (n != null) {
                if (n.nodeType == Node.TEXT_NODE) out.append(Html.esc(n.nodeValue ?: ""))
                else if (n is Element) when (n.tagName) {
                    "text:span" -> {
                        val st = n.getAttribute("text:style-name"); val b = st in bold; val i = st in italic
                        if (b) out.append("<b>"); if (i) out.append("<i>")
                        inline(n, out)
                        if (i) out.append("</i>"); if (b) out.append("</b>")
                    }
                    "text:s" -> out.append("&nbsp;".repeat(n.getAttribute("text:c").toIntOrNull() ?: 1))
                    "text:tab" -> out.append("&emsp;")
                    "text:line-break" -> out.append("<br>")
                    "text:a" -> { out.append("<a href=\"").append(Html.esc(n.getAttribute("xlink:href"))).append("\">"); inline(n, out); out.append("</a>") }
                    "draw:frame" -> n.kid("draw:image")?.let { out.append(pkg.image(it.getAttribute("xlink:href"))) }
                    else -> inline(n, out)
                }
                n = n.nextSibling
            }
        }
        fun blocks(parent: Element) {
            for (e in parent.kids()) when (e.tagName) {
                "text:h" -> { val l = (e.getAttribute("text:outline-level").toIntOrNull() ?: 1).coerceIn(1, 6); sb.append("<h$l>"); inline(e, sb); sb.append("</h$l>\n") }
                "text:p" -> { sb.append("<p>"); val s = sb.length; inline(e, sb); if (sb.length == s) sb.append("&nbsp;"); sb.append("</p>\n") }
                "text:list" -> { sb.append("<ul>"); e.kids("text:list-item").forEach { sb.append("<li>"); blocks(it); sb.append("</li>") }; sb.append("</ul>\n") }
                "table:table" -> {
                    e.getAttribute("table:name").takeIf { it.isNotEmpty() && parent.tagName == "office:spreadsheet" }?.let { sb.append("<h3>").append(Html.esc(it)).append("</h3>") }
                    sb.append("<table>")
                    var rows = 0
                    for (tr in e.deep("table:table-row")) {
                        if (tr.textContent.isNullOrBlank() || ++rows > 4000) continue
                        sb.append("<tr>")
                        var cols = 0
                        for (tc in tr.kids("table:table-cell")) {
                            val rep = Math.min(tc.getAttribute("table:number-columns-repeated").toIntOrNull() ?: 1, if (tc.textContent.isNullOrEmpty()) 1 else 60)
                            repeat(rep) { if (cols++ < 60) { sb.append("<td>"); blocks(tc); sb.append("</td>") } }
                        }
                        sb.append("</tr>\n")
                    }
                    sb.append("</table>\n")
                }
                "text:section", "office:text", "office:spreadsheet" -> blocks(e)
            }
        }
        root.kid("office:body")?.let { blocks(it) }
        Html.page(sb.ifEmpty { "<p class=\"note\">Empty document</p>" })
    }
}
