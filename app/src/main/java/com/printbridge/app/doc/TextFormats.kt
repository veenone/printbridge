package com.printbridge.app.doc

/** Shared HTML shell. Every non-PDF, non-image document becomes HTML and is then laid out to PDF by WebView. */
object Html {
    fun esc(s: CharSequence): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) when (c) {
            '&' -> sb.append("&amp;"); '<' -> sb.append("&lt;"); '>' -> sb.append("&gt;"); '"' -> sb.append("&quot;")
            else -> sb.append(c)
        }
        return sb.toString()
    }

    private const val CSS = """
        html,body{margin:0;padding:0}
        body{font-family:sans-serif;font-size:11pt;line-height:1.4;color:#000;word-wrap:break-word}
        h1{font-size:20pt;margin:.6em 0 .3em} h2{font-size:16pt;margin:.6em 0 .3em} h3{font-size:13pt;margin:.5em 0 .3em}
        h4,h5,h6{font-size:11pt;margin:.5em 0 .2em}
        p{margin:0 0 .55em} img{max-width:100%;height:auto}
        table{border-collapse:collapse;margin:.4em 0;max-width:100%} td,th{border:1px solid #777;padding:2pt 5pt;vertical-align:top}
        th{background:#eee} tr{page-break-inside:avoid}
        pre{white-space:pre-wrap;word-break:break-word;font-family:monospace;font-size:9.5pt;background:#f4f4f4;padding:6pt;margin:.4em 0}
        pre.txt{background:none;padding:0;font-size:10pt}
        code{font-family:monospace;font-size:92%;background:#f1f1f1}
        blockquote{margin:.4em 0 .4em 0;padding-left:10pt;border-left:3pt solid #bbb;color:#333}
        hr{border:0;border-top:1px solid #888;margin:.8em 0}
        .pb{page-break-after:always;height:0} .li{margin:0 0 .25em}
        .slide{page-break-after:always} .slide:last-child{page-break-after:auto}
        .note{color:#666;font-size:9pt}
    """

    fun page(body: CharSequence, title: String = ""): String =
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>${esc(title)}</title><style>$CSS</style></head><body>$body</body></html>"
}

object PlainText {
    fun toHtml(text: String): String = Html.page("<pre class=\"txt\">" + Html.esc(text) + "</pre>")
}

object Markdown {
    private val heading = Regex("^(#{1,6})\\s+(.*?)\\s*#*$")
    private val hr = Regex("^([-*_])(\\s*\\1){2,}$")
    private val listItem = Regex("^(\\s*)([-*+]|\\d+[.)])\\s+(.*)$")
    private val tableSep = Regex("^\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?$")

    fun toHtml(md: String): String = Html.page(body(md))

    fun body(md: String): String {
        val lines = md.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = StringBuilder()
        val para = StringBuilder()
        fun flush() {
            if (para.isNotEmpty()) { out.append("<p>").append(inline(para.toString().trim())).append("</p>\n"); para.setLength(0) }
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val t = line.trim()
            val h = heading.matchEntire(t)
            when {
                t.startsWith("```") || t.startsWith("~~~") -> {
                    flush()
                    val fence = t.substring(0, 3)
                    val code = StringBuilder()
                    i++
                    while (i < lines.size && !lines[i].trim().startsWith(fence)) { code.append(lines[i]).append('\n'); i++ }
                    i++
                    out.append("<pre><code>").append(Html.esc(code)).append("</code></pre>\n")
                }
                t.isEmpty() -> { flush(); i++ }
                h != null -> {
                    flush()
                    val n = h.groupValues[1].length
                    out.append("<h$n>").append(inline(h.groupValues[2])).append("</h$n>\n"); i++
                }
                hr.matches(t) -> { flush(); out.append("<hr>\n"); i++ }
                t.startsWith(">") -> {
                    flush()
                    val q = StringBuilder()
                    while (i < lines.size && lines[i].trim().startsWith(">")) { q.append(lines[i].trim().removePrefix(">").removePrefix(" ")).append('\n'); i++ }
                    out.append("<blockquote>").append(body(q.toString())).append("</blockquote>\n")
                }
                t.contains('|') && i + 1 < lines.size && tableSep.matches(lines[i + 1].trim()) -> {
                    flush()
                    fun cells(s: String) = s.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }
                    out.append("<table><tr>")
                    cells(t).forEach { out.append("<th>").append(inline(it)).append("</th>") }
                    out.append("</tr>\n")
                    i += 2
                    while (i < lines.size && lines[i].contains('|') && lines[i].isNotBlank()) {
                        out.append("<tr>")
                        cells(lines[i]).forEach { out.append("<td>").append(inline(it)).append("</td>") }
                        out.append("</tr>\n"); i++
                    }
                    out.append("</table>\n")
                }
                listItem.matches(line) -> { flush(); i = list(lines, i, out) }
                else -> { para.append(t); para.append(if (line.endsWith("  ")) "<br>" else " "); i++ }
            }
        }
        flush()
        return out.toString()
    }

    private fun list(lines: List<String>, start: Int, out: StringBuilder): Int {
        val stack = ArrayList<Pair<Int, String>>()
        var i = start
        while (i < lines.size) {
            val m = listItem.matchEntire(lines[i])
            if (m == null) {
                if (lines[i].isBlank() && i + 1 < lines.size && listItem.matches(lines[i + 1])) { i++; continue }
                if (lines[i].isNotBlank() && lines[i].startsWith("  ")) { out.append(' ').append(inline(lines[i].trim())); i++; continue }
                break
            }
            val indent = m.groupValues[1].replace("\t", "    ").length
            val tag = if (m.groupValues[2][0].isDigit()) "ol" else "ul"
            while (stack.isNotEmpty() && stack[stack.size - 1].first > indent) out.append("</li></").append(stack.removeAt(stack.size - 1).second).append(">")
            if (stack.isEmpty() || indent > stack[stack.size - 1].first) { out.append("<$tag>"); stack.add(indent to tag) }
            else out.append("</li>")
            var text = m.groupValues[3]
            if (text.startsWith("[ ] ")) text = "☐ " + text.substring(4)
            else if (text.startsWith("[x] ", true)) text = "☑ " + text.substring(4)
            out.append("<li>").append(inline(text))
            i++
        }
        while (stack.isNotEmpty()) out.append("</li></").append(stack.removeAt(stack.size - 1).second).append(">")
        out.append('\n')
        return i
    }

    fun inline(s: String): String {
        val codes = ArrayList<String>()
        var t = Regex("`([^`]+)`").replace(s) { codes.add(Html.esc(it.groupValues[1])); "\u0001${codes.size - 1}\u0001" }
        t = Html.esc(t).replace("&lt;br&gt;", "<br>")
        t = Regex("!\\[([^\\]]*)]\\(([^)\\s]+)[^)]*\\)").replace(t) { "<img alt=\"${it.groupValues[1]}\" src=\"${it.groupValues[2]}\">" }
        t = Regex("\\[([^\\]]+)]\\(([^)\\s]+)[^)]*\\)").replace(t) { "<a href=\"${it.groupValues[2]}\">${it.groupValues[1]}</a>" }
        t = Regex("\\*\\*(.+?)\\*\\*").replace(t, "<b>$1</b>")
        t = Regex("(?<!\\w)__(.+?)__(?!\\w)").replace(t, "<b>$1</b>")
        t = Regex("\\*(.+?)\\*").replace(t, "<i>$1</i>")
        t = Regex("(?<!\\w)_(.+?)_(?!\\w)").replace(t, "<i>$1</i>")
        t = Regex("~~(.+?)~~").replace(t, "<s>$1</s>")
        return Regex("\u0001(\\d+)\u0001").replace(t) { "<code>${codes[it.groupValues[1].toInt()]}</code>" }
    }
}

object Csv {
    fun toHtml(text: String): String {
        val sep = if (text.lineSequence().firstOrNull()?.count { it == ';' } ?: 0 > (text.lineSequence().firstOrNull()?.count { it == ',' } ?: 0)) ';' else ','
        val sb = StringBuilder("<table>")
        val cell = StringBuilder()
        var row = ArrayList<String>()
        var quoted = false
        var first = true
        fun endRow() {
            row.add(cell.toString()); cell.setLength(0)
            if (row.size > 1 || row[0].isNotEmpty()) {
                sb.append("<tr>")
                val tag = if (first) "th" else "td"
                row.forEach { sb.append("<$tag>").append(Html.esc(it)).append("</$tag>") }
                sb.append("</tr>\n"); first = false
            }
            row = ArrayList()
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { cell.append('"'); i++ } else quoted = false }
                else cell.append(c)
            } else when (c) {
                '"' -> quoted = true
                sep -> { row.add(cell.toString()); cell.setLength(0) }
                '\n' -> endRow()
                '\r' -> {}
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
        return Html.page(sb.append("</table>"))
    }
}

/** RTF to text: keeps paragraphs and characters, drops formatting. */
object Rtf {
    private val skipGroups = setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "object", "themedata", "datastore", "generator")

    fun toHtml(rtf: String): String {
        val out = StringBuilder()
        var depth = 0
        var skipDepth = -1
        var i = 0
        var ucSkip = 0
        while (i < rtf.length) {
            val c = rtf[i]
            when {
                c == '{' -> { depth++; i++ }
                c == '}' -> { if (depth == skipDepth) skipDepth = -1; depth--; i++ }
                c == '\\' -> {
                    i++
                    if (i >= rtf.length) break
                    val n = rtf[i]
                    if (n == '\\' || n == '{' || n == '}') { if (skipDepth < 0) out.append(n); i++ }
                    else if (n == '\'') {
                        val hex = rtf.substring(i + 1, Math.min(i + 3, rtf.length))
                        if (skipDepth < 0 && ucSkip == 0) runCatching { out.append(String(byteArrayOf(hex.toInt(16).toByte()), charset("windows-1252"))) }
                        if (ucSkip > 0) ucSkip--
                        i += 3
                    } else if (n == '*') { if (skipDepth < 0) skipDepth = depth; i++ }
                    else if (n == '~') { out.append(' '); i++ }
                    else if (n.isLetter()) {
                        val s = i
                        while (i < rtf.length && rtf[i].isLetter()) i++
                        val word = rtf.substring(s, i)
                        val ns = i
                        if (i < rtf.length && (rtf[i] == '-' || rtf[i].isDigit())) { i++; while (i < rtf.length && rtf[i].isDigit()) i++ }
                        val num = rtf.substring(ns, i).toIntOrNull()
                        if (i < rtf.length && rtf[i] == ' ') i++
                        if (word in skipGroups && skipDepth < 0) skipDepth = depth
                        if (skipDepth < 0) when (word) {
                            "par", "line", "sect", "page", "row" -> out.append('\n')
                            "tab", "cell" -> out.append('\t')
                            "u" -> if (num != null) { out.append((if (num < 0) num + 65536 else num).toChar()); ucSkip = 1 }
                            "emdash" -> out.append('—'); "endash" -> out.append('–')
                            "lquote" -> out.append('‘'); "rquote" -> out.append('’')
                            "ldblquote" -> out.append('“'); "rdblquote" -> out.append('”')
                            "bullet" -> out.append('•')
                        }
                    } else i++
                }
                c == '\r' || c == '\n' -> i++
                else -> { if (skipDepth < 0) { if (ucSkip > 0) ucSkip-- else out.append(c) }; i++ }
            }
        }
        val body = out.toString().split('\n').joinToString("") { "<p>" + Html.esc(it) + "</p>\n" }
        return Html.page(body)
    }
}
