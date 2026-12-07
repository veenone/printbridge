package com.printbridge.app.encode

import com.printbridge.app.core.Duplex
import com.printbridge.app.core.Language
import com.printbridge.app.core.Paper
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer

/** A composed sheet, read one row of ARGB pixels at a time so encoders never hold a second copy. */
interface RasterPage {
    val width: Int
    val height: Int
    fun row(y: Int, out: IntArray)
}

class ArrayPage(override val width: Int, override val height: Int, val argb: IntArray) : RasterPage {
    override fun row(y: Int, out: IntArray) { System.arraycopy(argb, y * width, out, 0, width) }
}

/** Job-wide parameters every encoder needs. */
class JobSpec(
    val dpi: Int,
    val color: Boolean,
    val paper: Paper,
    val widthPt: Float,
    val heightPt: Float,
    val copies: Int = 1,
    val duplex: Duplex = Duplex.OFF,
    val sheets: Int = 1,
    val pjl: Boolean = false,
    val cut: Boolean = false,
    val init: ByteArray = ByteArray(0),
    val finish: ByteArray = ByteArray(0),
    /** JPEG compressor for encoders that embed JPEG (PostScript). Supplied by the Android layer. */
    val jpeg: ((RasterPage) -> ByteArray)? = null
)

interface Encoder {
    fun begin(out: OutputStream, spec: JobSpec)
    fun page(out: OutputStream, page: RasterPage, spec: JobSpec)
    fun end(out: OutputStream, spec: JobSpec)

    companion object {
        fun forLanguage(l: Language): Encoder = when (l) {
            Language.PWG -> PwgEncoder()
            Language.URF -> UrfEncoder()
            Language.PCL5 -> PclEncoder(false)
            Language.PCL5C -> PclEncoder(true)
            Language.ESCPOS -> EscPosEncoder()
            Language.ESCP2 -> Escp2Encoder()
            Language.POSTSCRIPT -> PostScriptEncoder()
            Language.PDF, Language.JPEG -> throw IllegalArgumentException("$l is produced by the Android layer")
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Pixel helpers
// ---------------------------------------------------------------------------------------------

internal fun gray(p: Int): Int = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8

internal fun toGray(src: IntArray, w: Int, out: ByteArray) { for (x in 0 until w) out[x] = gray(src[x]).toByte() }

internal fun toRgb(src: IntArray, w: Int, out: ByteArray) {
    var o = 0
    for (x in 0 until w) {
        val p = src[x]
        out[o++] = (p shr 16).toByte(); out[o++] = (p shr 8).toByte(); out[o++] = p.toByte()
    }
}

/** Floyd-Steinberg error diffusion to 1 bit per pixel, 1 = black. Pure black/white input passes through untouched. */
class Ditherer(private val w: Int) {
    private var cur = IntArray(w + 2)
    private var next = IntArray(w + 2)

    fun row(src: IntArray, x0: Int, out: ByteArray) {
        java.util.Arrays.fill(out, 0)
        for (x in 0 until w) {
            val v = gray(src[x0 + x]) + (cur[x + 1] shr 4)
            val black = v < 128
            if (black) out[x shr 3] = (out[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
            val err = v - (if (black) 0 else 255)
            cur[x + 2] += err * 7
            next[x] += err * 3
            next[x + 1] += err * 5
            next[x + 2] += err
        }
        val t = cur; cur = next; next = t
        java.util.Arrays.fill(next, 0)
    }
}

/** PWG/URF run-length coding of one line, in units of `bpp` bytes. */
internal fun packPixels(line: ByteArray, bpp: Int, out: OutputStream) {
    val n = line.size / bpp
    fun same(a: Int, b: Int): Boolean {
        for (k in 0 until bpp) if (line[a * bpp + k] != line[b * bpp + k]) return false
        return true
    }
    var i = 0
    while (i < n) {
        var run = 1
        while (i + run < n && run < 128 && same(i, i + run)) run++
        if (run > 1) {
            out.write(run - 1); out.write(line, i * bpp, bpp); i += run
        } else {
            var j = i + 1
            while (j < n && j - i < 128 && !(j + 1 < n && same(j, j + 1))) j++
            val cnt = j - i
            if (cnt == 1) { out.write(0); out.write(line, i * bpp, bpp) }
            else { out.write(257 - cnt); out.write(line, i * bpp, cnt * bpp) }
            i = j
        }
    }
}

/** TIFF PackBits (PCL compression mode 2), byte oriented. */
internal fun packBits(src: ByteArray, len: Int, out: ByteArrayOutputStream) {
    var i = 0
    while (i < len) {
        var run = 1
        while (i + run < len && run < 128 && src[i + run] == src[i]) run++
        if (run > 1) {
            out.write((257 - run) and 0xFF); out.write(src[i].toInt()); i += run
        } else {
            var j = i + 1
            while (j < len && j - i < 128 && !(j + 1 < len && src[j] == src[j + 1])) j++
            out.write(j - i - 1); out.write(src, i, j - i); i = j
        }
    }
}

/** Shared body for PWG and URF: every line is prefixed by a repeat count for identical lines. */
private fun writeRasterBody(out: OutputStream, page: RasterPage, color: Boolean) {
    val w = page.width
    val bpp = if (color) 3 else 1
    val argb = IntArray(w)
    var prev: ByteArray? = null
    var repeat = 0
    val buf = ByteArrayOutputStream(w * bpp + 16)
    fun flush() {
        val p = prev ?: return
        buf.reset(); packPixels(p, bpp, buf)
        out.write(repeat - 1); buf.writeTo(out)
    }
    for (y in 0 until page.height) {
        page.row(y, argb)
        val line = ByteArray(w * bpp)
        if (color) toRgb(argb, w, line) else toGray(argb, w, line)
        if (prev != null && repeat < 256 && java.util.Arrays.equals(prev, line)) { repeat++; continue }
        flush(); prev = line; repeat = 1
    }
    flush()
}

// ---------------------------------------------------------------------------------------------
// PWG Raster (IPP Everywhere / Mopria)
// ---------------------------------------------------------------------------------------------

class PwgEncoder : Encoder {
    override fun begin(out: OutputStream, spec: JobSpec) { out.write("RaS2".toByteArray(Charsets.US_ASCII)) }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val h = ByteBuffer.allocate(1796)
        fun str(off: Int, s: String) { h.position(off); h.put(s.toByteArray(Charsets.US_ASCII)) }
        val bpp = if (spec.color) 24 else 8
        str(0, "PwgRaster")
        h.putInt(272, if (spec.duplex != Duplex.OFF) 1 else 0)
        h.putInt(276, spec.dpi); h.putInt(280, spec.dpi)
        h.putInt(340, 1)
        h.putInt(352, Math.round(page.width * 72f / spec.dpi)); h.putInt(356, Math.round(page.height * 72f / spec.dpi))
        h.putInt(368, if (spec.duplex == Duplex.SHORT_EDGE) 1 else 0)
        h.putInt(372, page.width); h.putInt(376, page.height)
        h.putInt(384, 8); h.putInt(388, bpp)
        h.putInt(392, page.width * bpp / 8)
        h.putInt(396, 0)
        h.putInt(400, if (spec.color) 19 else 18)      // sRGB / sGray
        h.putInt(420, if (spec.color) 3 else 1)
        h.putInt(452, spec.sheets)                     // TotalPageCount
        h.putInt(456, 1); h.putInt(460, 1)             // CrossFeedTransform, FeedTransform
        h.putInt(472, page.width); h.putInt(476, page.height) // ImageBoxRight, ImageBoxBottom
        h.putInt(480, 0xFFFFFF)                        // AlternatePrimary
        h.putInt(484, 4)                               // PrintQuality normal
        str(1732, spec.paper.ippName)
        out.write(h.array())
        writeRasterBody(out, page, spec.color)
    }

    override fun end(out: OutputStream, spec: JobSpec) {}
}

// ---------------------------------------------------------------------------------------------
// Apple Raster (AirPrint)
// ---------------------------------------------------------------------------------------------

class UrfEncoder : Encoder {
    override fun begin(out: OutputStream, spec: JobSpec) {
        out.write("UNIRAST".toByteArray(Charsets.US_ASCII)); out.write(0)
        out.write(ByteBuffer.allocate(4).putInt(spec.sheets).array())
    }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val h = ByteBuffer.allocate(32)
        h.put(0, (if (spec.color) 24 else 8).toByte())
        h.put(1, (if (spec.color) 1 else 0).toByte())
        h.put(2, when (spec.duplex) { Duplex.OFF -> 1; Duplex.SHORT_EDGE -> 2; Duplex.LONG_EDGE -> 3 }.toByte())
        h.put(3, 4)
        h.putInt(12, page.width); h.putInt(16, page.height); h.putInt(20, spec.dpi)
        out.write(h.array())
        writeRasterBody(out, page, spec.color)
    }

    override fun end(out: OutputStream, spec: JobSpec) {}
}

// ---------------------------------------------------------------------------------------------
// PCL 5 raster graphics (mono 1-bit dithered, or PCL 5c direct-by-pixel RGB)
// ---------------------------------------------------------------------------------------------

class PclEncoder(private val colorCapable: Boolean) : Encoder {
    private fun esc(out: OutputStream, s: String) { out.write(27); out.write(s.toByteArray(Charsets.US_ASCII)) }
    private val uel = "\u001B%-12345X"

    override fun begin(out: OutputStream, spec: JobSpec) {
        if (spec.pjl) out.write("$uel@PJL\r\n@PJL ENTER LANGUAGE=PCL\r\n".toByteArray(Charsets.US_ASCII))
        out.write(spec.init)
        esc(out, "E")
        esc(out, "&l${spec.copies}X")
        esc(out, "&l${when (spec.duplex) { Duplex.OFF -> 0; Duplex.LONG_EDGE -> 1; Duplex.SHORT_EDGE -> 2 }}S")
        if (spec.paper.pclCode != 0) esc(out, "&l${spec.paper.pclCode}A")
        esc(out, "&l0O"); esc(out, "&l0E"); esc(out, "&l0L")
    }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val color = colorCapable && spec.color
        // PCL places the cursor origin about 1/4 inch in from the left edge; trim that much so the sheet stays centred.
        val skip = Math.min(page.width / 4, (if (spec.paper == Paper.LETTER || spec.paper == Paper.LEGAL) 75 else 71) * spec.dpi / 300)
        val w = page.width - 2 * skip
        esc(out, "*t${spec.dpi}R")
        if (color) { esc(out, "*v6W"); out.write(byteArrayOf(0, 3, 0, 8, 8, 8)) }
        esc(out, "*p0x0Y")
        esc(out, "*r${w}s${page.height}T")
        esc(out, "*r1A")
        esc(out, "*b2M")
        val argb = IntArray(page.width)
        val buf = ByteArrayOutputStream(w)
        if (color) {
            val line = ByteArray(w * 3)
            val tmp = IntArray(w)
            for (y in 0 until page.height) {
                page.row(y, argb); System.arraycopy(argb, skip, tmp, 0, w); toRgb(tmp, w, line)
                buf.reset(); packBits(line, line.size, buf)
                esc(out, "*b${buf.size()}W"); buf.writeTo(out)
            }
        } else {
            val d = Ditherer(w)
            val line = ByteArray((w + 7) / 8)
            for (y in 0 until page.height) {
                page.row(y, argb); d.row(argb, skip, line)
                var len = line.size
                while (len > 0 && line[len - 1].toInt() == 0) len--
                buf.reset(); packBits(line, len, buf)
                esc(out, "*b${buf.size()}W"); buf.writeTo(out)
            }
        }
        esc(out, "*rC")
        out.write(12)
    }

    override fun end(out: OutputStream, spec: JobSpec) {
        esc(out, "E")
        out.write(spec.finish)
        if (spec.pjl) out.write(uel.toByteArray(Charsets.US_ASCII))
    }
}

// ---------------------------------------------------------------------------------------------
// ESC/POS raster (thermal receipt printers)
// ---------------------------------------------------------------------------------------------

class EscPosEncoder : Encoder {
    override fun begin(out: OutputStream, spec: JobSpec) { out.write(byteArrayOf(27, '@'.code.toByte())); out.write(spec.init) }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val w = page.width
        val bytes = (w + 7) / 8
        val argb = IntArray(w)
        val d = Ditherer(w)
        val line = ByteArray(bytes)
        var y = 0
        while (y < page.height) {
            val rows = Math.min(128, page.height - y)
            out.write(byteArrayOf(0x1D, 'v'.code.toByte(), '0'.code.toByte(), 0,
                (bytes and 255).toByte(), (bytes shr 8).toByte(), (rows and 255).toByte(), (rows shr 8).toByte()))
            for (r in 0 until rows) { page.row(y + r, argb); d.row(argb, 0, line); out.write(line) }
            y += rows
        }
        out.write(byteArrayOf(27, 'd'.code.toByte(), 3))
        if (spec.cut) out.write(byteArrayOf(0x1D, 'V'.code.toByte(), 66, 0))
    }

    override fun end(out: OutputStream, spec: JobSpec) { out.write(spec.finish) }
}

// ---------------------------------------------------------------------------------------------
// ESC/P2 (Epson inkjets on USB), monochrome raster. Experimental: the commands follow the ESC/P2
// reference (ESC @, ESC ( U, ESC ( G, ESC ( C, ESC ( c, ESC .). Paper feed between rows is untested on hardware.
// ---------------------------------------------------------------------------------------------

class Escp2Encoder : Encoder {
    private fun esc(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun le32(v: Int) = esc(v, v shr 8, v shr 16, v shr 24)

    override fun begin(out: OutputStream, spec: JobSpec) {
        val unit = 3600 / spec.dpi                      // one dot in 1/3600 inch
        out.write(esc(27, '@'.code))
        out.write(esc(27, '('.code, 'U'.code, 5, 0, unit, unit, unit, 0x10, 0x0E))   // units, base 3600 (LE)
        out.write(esc(27, '('.code, 'G'.code, 1, 0, 1))                               // graphics mode on
        val len = Math.round(spec.heightPt * spec.dpi / 72f)                          // page length in units
        out.write(esc(27, '('.code, 'C'.code, 4, 0) + le32(len))
        out.write(esc(27, '('.code, 'c'.code, 8, 0) + le32(0) + le32(len))           // top margin 0
        out.write(spec.init)
    }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val unit = 3600 / spec.dpi
        val w = page.width
        val argb = IntArray(w)
        // Ink order for ESC r: black, magenta, cyan, yellow. Colour jobs take four passes per row, mono takes black only.
        val inks = if (spec.color) intArrayOf(0, 1, 2, 4) else intArrayOf(0)
        val amounts = Array(inks.size) { IntArray(w) }
        val dithers = Array(inks.size) { Ditherer(w) }
        val pixel = IntArray(w)
        val line = ByteArray((w + 7) / 8)
        for (y in 0 until page.height) {
            page.row(y, argb)
            for (x in 0 until w) {
                val p = argb[x]
                val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
                if (spec.color) {
                    // Grey removal: black takes the part common to all three inks, the colours take the rest.
                    val c = 255 - r; val m = 255 - g; val yy = 255 - b
                    val k = minOf(c, m, yy)
                    amounts[0][x] = k; amounts[1][x] = m - k; amounts[2][x] = c - k; amounts[3][x] = yy - k
                } else {
                    amounts[0][x] = 255 - (r * 299 + g * 587 + b * 114) / 1000
                }
            }
            for ((i, ink) in inks.withIndex()) {
                // Dithering takes grey pixels: the darker the grey, the more ink. Ink amount becomes 255 - amount.
                for (x in 0 until w) { val v = 255 - amounts[i][x]; pixel[x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v }
                dithers[i].row(pixel, 0, line)
                out.write(esc(27, 'r'.code, ink))                                         // ESC r: ink for the next raster
                out.write(esc(27, '.'.code, 0, unit, unit, 1, w and 255, w shr 8))       // ESC .: uncompressed, one line
                out.write(line)
                out.write(13)                                                             // CR: back to the left margin for the next ink
            }
            out.write(esc(27, '('.code, 'v'.code, 2, 0, 1, 0))                            // ESC ( v: feed one unit (1/360 inch) to the next row
        }
        out.write(12)                                                                     // FF: eject the sheet
    }

    override fun end(out: OutputStream, spec: JobSpec) { out.write(spec.finish); out.write(esc(27, '@'.code)) }
}

// ---------------------------------------------------------------------------------------------
// PostScript Level 2 (each sheet is a JPEG image, ASCII85 wrapped so the stream stays 7-bit clean)
// ---------------------------------------------------------------------------------------------

class PostScriptEncoder : Encoder {
    private var n = 0
    private fun w(out: OutputStream, s: String) = out.write(s.toByteArray(Charsets.US_ASCII))

    override fun begin(out: OutputStream, spec: JobSpec) {
        n = 0
        out.write(spec.init)
        w(out, "%!PS-Adobe-3.0\n%%Pages: ${spec.sheets}\n%%EndComments\n")
        val dup = spec.duplex != Duplex.OFF
        w(out, "<< /Duplex $dup /Tumble ${spec.duplex == Duplex.SHORT_EDGE} /NumCopies ${spec.copies} >> setpagedevice\n")
    }

    override fun page(out: OutputStream, page: RasterPage, spec: JobSpec) {
        val jpeg = (spec.jpeg ?: throw IllegalStateException("PostScript needs a JPEG compressor"))(page)
        n++
        val pw = page.width * 72f / spec.dpi
        val ph = page.height * 72f / spec.dpi
        w(out, "%%Page: $n $n\n<< /PageSize [$pw $ph] >> setpagedevice\ngsave\n$pw $ph scale\n")
        // Android's JPEG compressor always writes three components, so the image is declared RGB even for mono jobs.
        w(out, "/DeviceRGB setcolorspace\n")
        w(out, "<< /ImageType 1 /Width ${page.width} /Height ${page.height} /BitsPerComponent 8 /Decode [0 1 0 1 0 1] " +
            "/ImageMatrix [${page.width} 0 0 -${page.height} 0 ${page.height}] " +
            "/DataSource currentfile /ASCII85Decode filter /DCTDecode filter >> image\n")
        ascii85(jpeg, out)
        w(out, "\ngrestore\nshowpage\n")
    }

    override fun end(out: OutputStream, spec: JobSpec) { w(out, "%%EOF\n"); out.write(spec.finish); out.write(4) }

    companion object {
        fun ascii85(data: ByteArray, out: OutputStream) {
            var col = 0
            fun put(c: Int) { out.write(c); if (++col >= 76) { out.write('\n'.code); col = 0 } }
            var i = 0
            while (i < data.size) {
                val n = Math.min(4, data.size - i)
                var v = 0L
                for (k in 0 until 4) v = (v shl 8) or (if (k < n) (data[i + k].toLong() and 255) else 0L)
                if (n == 4 && v == 0L) put('z'.code)
                else {
                    val c = IntArray(5)
                    for (k in 4 downTo 0) { c[k] = (v % 85).toInt(); v /= 85 }
                    for (k in 0..n) put(c[k] + 33)
                }
                i += n
            }
            out.write("~>".toByteArray(Charsets.US_ASCII))
        }
    }
}
