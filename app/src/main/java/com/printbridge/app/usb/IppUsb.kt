package com.printbridge.app.usb

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * IPP-USB (USB class 7, subclass 1, protocol 4): HTTP/1.1 carried over the printer's bulk pipes.
 * A loopback server relays each HTTP request over USB, so the IPP client keeps using plain HttpURLConnection.
 */
class IppUsb internal constructor(usb: UsbManager, dev: UsbDevice, private val itf: UsbInterface) : AutoCloseable {
    private val inEp: UsbEndpoint = bulk(UsbConstants.USB_DIR_IN) ?: throw IOException("IPP-USB interface has no bulk IN endpoint")
    private val outEp: UsbEndpoint = bulk(UsbConstants.USB_DIR_OUT) ?: throw IOException("IPP-USB interface has no bulk OUT endpoint")
    private val conn: UsbDeviceConnection = usb.openDevice(dev) ?: throw IOException("Cannot open USB device (permission denied?)")
    private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
    @Volatile private var closed = false

    init {
        if (!conn.claimInterface(itf, true)) { conn.close(); throw IOException("Cannot claim the IPP-USB interface") }
        Thread({ serve() }, "ipp-usb").apply { isDaemon = true; start() }
    }

    private fun bulk(dir: Int): UsbEndpoint? =
        (0 until itf.endpointCount).map { itf.getEndpoint(it) }
            .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == dir }

    /** Connection for an IPP request: same path, but served by the loopback relay. */
    fun open(url: URL): HttpURLConnection =
        URL("http://127.0.0.1:${server.localPort}${url.file}").openConnection() as HttpURLConnection

    private fun serve() {
        while (!closed) {
            val s = try { server.accept() } catch (_: IOException) { break }
            try { s.use { relay(it) } } catch (_: IOException) { /* the caller sees the failure as a closed connection */ }
        }
    }

    private fun relay(s: Socket) {
        val client = BufferedInputStream(s.getInputStream())
        val head = readHead(client)
        writeOut(head)
        copyBody(client, head, s.getOutputStream(), request = true)

        val printer = UsbIn()
        val rhead = readHead(printer)
        // One request per connection keeps the relay simple: HttpURLConnection then opens a fresh socket each time.
        val out = ByteArrayOutputStream()
        for (line in String(rhead, Charsets.ISO_8859_1).split("\r\n")) {
            if (line.isEmpty() || line.startsWith("connection:", true)) continue
            out.write((line + "\r\n").toByteArray(Charsets.ISO_8859_1))
        }
        out.write("Connection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        val o = s.getOutputStream()
        o.write(out.toByteArray())
        copyBody(printer, rhead, o, request = false)
        o.flush()
    }

    /** Reads up to and including the blank line that ends an HTTP head. */
    private fun readHead(i: InputStream): ByteArray {
        val b = ByteArrayOutputStream()
        while (true) {
            val line = readLine(i)
            b.write(line)
            if (line.size <= 2) return b.toByteArray()
        }
    }

    private fun readLine(i: InputStream): ByteArray {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = i.read()
            if (c < 0) throw IOException("Connection closed inside an HTTP message")
            b.write(c)
            if (c == '\n'.code) return b.toByteArray()
            if (b.size() > 8192) throw IOException("HTTP header line too long")
        }
    }

    private fun header(head: ByteArray, name: String): String? =
        String(head, Charsets.ISO_8859_1).split("\r\n").firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()

    /** Copies the message body that follows `head`, using Content-Length or chunked framing. */
    private fun copyBody(i: InputStream, head: ByteArray, o: OutputStream, request: Boolean) {
        val chunked = header(head, "Transfer-Encoding")?.contains("chunked", true) == true
        val length = header(head, "Content-Length")?.toLongOrNull()
        when {
            chunked -> copyChunked(i, o, request)
            length != null -> copyFixed(i, o, length, request)
            request -> Unit    // a request without a body
            else -> throw IOException("Printer response has no length")
        }
        o.flush()
    }

    private fun copyFixed(i: InputStream, o: OutputStream, n: Long, request: Boolean) {
        val buf = ByteArray(16 * 1024)
        var left = n
        while (left > 0) {
            val r = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw IOException("Connection closed inside an HTTP body")
            if (request) writeOut(buf, 0, r) else o.write(buf, 0, r)
            left -= r
        }
    }

    private fun copyChunked(i: InputStream, o: OutputStream, request: Boolean) {
        while (true) {
            val line = readLine(i)
            emit(line, o, request)
            val size = String(line, Charsets.ISO_8859_1).trim().substringBefore(';').toLong(16)
            if (size == 0L) {
                while (true) { val t = readLine(i); emit(t, o, request); if (t.size <= 2) return }
            }
            copyFixed(i, o, size, request)
            emit(readLine(i), o, request)
        }
    }

    private fun emit(b: ByteArray, o: OutputStream, request: Boolean) = if (request) writeOut(b, 0, b.size) else o.write(b)
    private fun writeOut(b: ByteArray) = writeOut(b, 0, b.size)

    /** Bulk OUT with the same stall handling as the job sender. */
    private fun writeOut(b: ByteArray, from: Int, n: Int) {
        var off = from
        val end = from + n
        var stalls = 0
        while (off < end) {
            val w = conn.bulkTransfer(outEp, b, off, end - off, 15000)
            if (w < 0) { if (++stalls > 8) throw IOException("USB transfer stalled while sending to the printer"); continue }
            stalls = 0; off += w
        }
    }

    /** Bulk IN as a stream. A printer may take a while to answer IPP, so timeouts are retried. */
    private inner class UsbIn : InputStream() {
        private val buf = ByteArray(16 * 1024)
        private var pos = 0
        private var len = 0

        override fun read(): Int {
            if (pos >= len) {
                var tries = 0
                while (true) {
                    len = conn.bulkTransfer(inEp, buf, 0, buf.size, 30000)
                    if (len > 0) break
                    if (len < 0 && ++tries > 6) throw IOException("USB read from the printer timed out")
                }
                pos = 0
            }
            return buf[pos++].toInt() and 255
        }

        override fun read(b: ByteArray, off: Int, n: Int): Int {
            if (n == 0) return 0
            val c = read()
            b[off] = c.toByte()
            var k = 1
            while (k < n && pos < len) { b[off + k] = buf[pos++]; k++ }
            return k
        }
    }

    override fun close() {
        closed = true
        runCatching { server.close() }
        runCatching { conn.releaseInterface(itf) }
        runCatching { conn.close() }
    }
}
