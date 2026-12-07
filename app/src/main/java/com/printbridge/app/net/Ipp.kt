package com.printbridge.app.net

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** Minimal IPP/2.0 request builder (RFC 8010 encoding). */
class IppRequest(op: Int, version: Int = 0x0200) {
    // version 0x0200 = IPP/2.0, 0x0101 = IPP/1.1 for older printers
    private val buf = ByteArrayOutputStream()
    private val out = DataOutputStream(buf)

    init { out.writeShort(version); out.writeShort(op); out.writeInt(1) }

    fun group(tag: Int): IppRequest { out.writeByte(tag); return this }

    private fun raw(tag: Int, name: String, value: ByteArray): IppRequest {
        val n = name.toByteArray(Charsets.UTF_8)
        out.writeByte(tag); out.writeShort(n.size); out.write(n); out.writeShort(value.size); out.write(value)
        return this
    }

    fun str(tag: Int, name: String, vararg values: String): IppRequest {
        values.forEachIndexed { i, v -> raw(tag, if (i == 0) name else "", v.toByteArray(Charsets.UTF_8)) }
        return this
    }

    fun int(tag: Int, name: String, v: Int): IppRequest =
        raw(tag, name, byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte()))

    /** Standard operation attributes every request starts with. */
    fun head(printerUri: String): IppRequest = group(OPERATION)
        .str(CHARSET, "attributes-charset", "utf-8")
        .str(LANGUAGE, "attributes-natural-language", "en")
        .str(URI, "printer-uri", printerUri)
        .str(NAME, "requesting-user-name", "PrintBridge")

    fun bytes(): ByteArray { val b = buf.toByteArray(); return b + byteArrayOf(END.toByte()) }

    companion object {
        const val OPERATION = 0x01; const val JOB = 0x02; const val END = 0x03
        const val INTEGER = 0x21; const val ENUM = 0x23
        const val KEYWORD = 0x44; const val URI = 0x45; const val CHARSET = 0x47; const val LANGUAGE = 0x48
        const val MIME = 0x49; const val NAME = 0x42
        const val PRINT_JOB = 0x0002; const val GET_PRINTER_ATTRIBUTES = 0x000B
    }
}

class IppResponse(val status: Int, val attrs: Map<String, List<Any>>) {
    val ok: Boolean get() = status < 0x0100
    fun strings(name: String): List<String> = attrs[name]?.map { it.toString() } ?: emptyList()
    fun string(name: String): String = strings(name).firstOrNull() ?: ""
    fun ints(name: String): List<Int> = attrs[name]?.filterIsInstance<Int>() ?: emptyList()

    companion object {
        fun parse(input: InputStream): IppResponse {
            val d = DataInputStream(input)
            d.readUnsignedShort()
            val status = d.readUnsignedShort()
            d.readInt()
            val attrs = LinkedHashMap<String, MutableList<Any>>()
            var last: MutableList<Any>? = null
            try {
                while (true) {
                    val tag = d.readUnsignedByte()
                    if (tag == IppRequest.END) break
                    if (tag < 0x10) { last = null; continue }
                    val name = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }.toString(Charsets.UTF_8)
                    val value = ByteArray(d.readUnsignedShort()).also { d.readFully(it) }
                    val v: Any = when (tag) {
                        0x21, 0x23 -> if (value.size == 4) java.nio.ByteBuffer.wrap(value).int else 0
                        0x22 -> value.isNotEmpty() && value[0].toInt() != 0
                        0x32 -> if (value.size >= 9) java.nio.ByteBuffer.wrap(value).int else 0
                        0x33 -> if (value.size == 8) java.nio.ByteBuffer.wrap(value).int else 0
                        0x34, 0x37, 0x4A -> continue
                        0x35, 0x36 -> if (value.size > 4) String(value, 4, value.size - 4, Charsets.UTF_8).substringAfter('\u0000') else ""
                        else -> String(value, Charsets.UTF_8)
                    }
                    if (name.isNotEmpty()) { last = attrs.getOrPut(name) { ArrayList() } }
                    last?.add(v)
                }
            } catch (_: EOFException) { /* tolerate truncated trailing data */ }
            return IppResponse(status, attrs)
        }
    }
}

/** Trust-on-first-use for printers, which almost always present self-signed certificates. */
object PinnedTls {
    fun fingerprint(c: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }

    fun apply(conn: HttpsURLConnection, pin: String, onFirstUse: (String) -> Unit) {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException("not a server") }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("printer sent no certificate")
                val fp = fingerprint(chain[0])
                if (pin.isBlank()) onFirstUse(fp)
                else if (!pin.equals(fp, true)) throw CertificateException("Printer certificate changed since it was first saved. Re-add the printer if this is expected.")
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), null)
        conn.sslSocketFactory = ctx.socketFactory
        // Identity is established by the pinned certificate, not by the (usually IP-address) host name.
        conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
    }
}

/** HTTP 426: the printer accepts IPP only over TLS (ipps://, same port). */
class TlsRequired : java.io.IOException("Printer needs a secure (IPPS) connection")

class IppClient(
    private val open: (URL) -> HttpURLConnection,
    private val tlsPin: String = "",
    private val onPin: (String) -> Unit = {}
) {
    /** Starts at IPP/2.0 and drops to 1.1 if the printer says it does not speak 2.0. */
    private var version = 0x0200

    private fun connect(uri: String): HttpURLConnection {
        val url = URL(uri.replaceFirst("ipps://", "https://").replaceFirst("ipp://", "http://"))
        val c = open(url)
        if (c is HttpsURLConnection) PinnedTls.apply(c, tlsPin, onPin)
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 8000
        c.readTimeout = 120000
        c.setRequestProperty("Content-Type", "application/ipp")
        return c
    }

    fun getAttributes(uri: String): IppResponse {
        val r = query(uri)
        if (r.status == 0x0503 && version == 0x0200) { version = 0x0101; return query(uri) }
        return r
    }

    private fun query(uri: String): IppResponse {
        val req = IppRequest(IppRequest.GET_PRINTER_ATTRIBUTES, version).head(uri)
            .str(IppRequest.KEYWORD, "requested-attributes",
                "printer-device-id", "printer-make-and-model", "printer-name", "document-format-supported",
                "media-supported", "media-default", "sides-supported", "print-color-mode-supported",
                "printer-resolution-supported", "pwg-raster-document-resolution-supported", "urf-supported",
                "pwg-raster-document-type-supported", "printer-state", "printer-state-reasons", "copies-supported")
            .bytes()
        val c = connect(uri)
        try {
            c.setFixedLengthStreamingMode(req.size)
            c.outputStream.use { it.write(req) }
            if (c.responseCode == 426) throw TlsRequired()
            if (c.responseCode != 200) throw java.io.IOException("Printer answered HTTP ${c.responseCode}")
            return c.inputStream.use { IppResponse.parse(it) }
        } finally { c.disconnect() }
    }

    /** `length` is the document size in bytes; sending it up front avoids chunked uploads, which some printers reject. */
    fun printJob(uri: String, mime: String, jobName: String, length: Long, jobAttrs: (IppRequest) -> Unit, body: (OutputStream) -> Unit): IppResponse {
        val req = IppRequest(IppRequest.PRINT_JOB, version).head(uri)
            .str(IppRequest.NAME, "job-name", jobName.take(200))
            .str(IppRequest.MIME, "document-format", mime)
        req.group(IppRequest.JOB)
        jobAttrs(req)
        val c = connect(uri)
        try {
            val head = req.bytes()
            c.setFixedLengthStreamingMode(head.size + length)
            c.outputStream.use { o -> o.write(head); body(o) }
            if (c.responseCode == 426) throw TlsRequired()
            if (c.responseCode != 200) throw java.io.IOException("Printer answered HTTP ${c.responseCode}")
            return c.inputStream.use { IppResponse.parse(it) }
        } finally { c.disconnect() }
    }
}

/** JetDirect / AppSocket: write the job to TCP 9100. */
object RawClient {
    fun send(sock: Socket, input: InputStream, onBytes: (Long) -> Unit) {
        sock.use { s ->
            val o = s.getOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf); if (n < 0) break
                o.write(buf, 0, n); total += n; onBytes(total)
            }
            o.flush()
            runCatching { s.shutdownOutput() }
            // Give the printer a moment to drain before the socket closes.
            runCatching { s.soTimeout = 1500; s.getInputStream().read() }
        }
    }

    /** Ask a PJL-capable printer who it is. Returns e.g. "HP LaserJet P2055dn", or null. */
    fun pjlInfoId(sock: Socket): String? = sock.use { s ->
        s.soTimeout = 2500
        s.getOutputStream().apply { write("\u001B%-12345X@PJL INFO ID\r\n\u001B%-12345X".toByteArray(Charsets.US_ASCII)); flush() }
        val sb = StringBuilder()
        val buf = ByteArray(512)
        try {
            val i = s.getInputStream()
            while (sb.length < 400) { val n = i.read(buf); if (n < 0) break; sb.append(String(buf, 0, n, Charsets.US_ASCII)); if (sb.count { it == '\n' } >= 2) break }
        } catch (_: Exception) { }
        sb.lines().map { it.trim().trim('\u000C') }.firstOrNull { it.isNotEmpty() && !it.startsWith("@PJL") }?.trim('"')
    }
}

/** LPD (RFC 1179). Needs the job size up front, which is why jobs are spooled to a file first. */
object LprClient {
    private fun ack(i: InputStream, step: String) {
        val r = i.read()
        if (r != 0) throw java.io.IOException("LPD refused at $step (code $r)")
    }

    fun send(sock: Socket, queue: String, file: File, jobName: String, onBytes: (Long) -> Unit) {
        sock.use { s ->
            s.soTimeout = 30000
            val o = s.getOutputStream(); val i = s.getInputStream()
            val host = "android"
            val name = jobName.filter { it.code in 33..126 }.take(60).ifEmpty { "job" }
            o.write("\u0002${queue.ifBlank { "lp" }}\n".toByteArray(Charsets.US_ASCII)); o.flush(); ack(i, "queue")
            val cf = "H$host\nPandroid\nJ$name\nldfA001$host\nUdfA001$host\nN$name\n".toByteArray(Charsets.US_ASCII)
            o.write("\u0002${cf.size} cfA001$host\n".toByteArray(Charsets.US_ASCII)); o.flush(); ack(i, "control header")
            o.write(cf); o.write(0); o.flush(); ack(i, "control file")
            o.write("\u0003${file.length()} dfA001$host\n".toByteArray(Charsets.US_ASCII)); o.flush(); ack(i, "data header")
            val buf = ByteArray(16 * 1024); var total = 0L
            file.inputStream().use { f -> while (true) { val n = f.read(buf); if (n < 0) break; o.write(buf, 0, n); total += n; onBytes(total) } }
            o.write(0); o.flush(); ack(i, "data file")
        }
    }
}
