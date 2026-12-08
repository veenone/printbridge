package com.printbridge.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException
import java.io.InputStream

/** USB host (OTG) access to printer-class devices: detection, IEEE 1284 Device ID, bulk job transfer. */
class UsbPort(ctx: Context) {
    private val app = ctx.applicationContext
    private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager

    private fun printerInterface(d: UsbDevice): UsbInterface? =
        (0 until d.interfaceCount).map { d.getInterface(it) }.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER }

    fun printers(): List<UsbDevice> = usb.deviceList.values.filter { printerInterface(it) != null }

    fun find(vid: Int, pid: Int): UsbDevice? = printers().firstOrNull { it.vendorId == vid && it.productId == pid }

    fun hasPermission(d: UsbDevice): Boolean = usb.hasPermission(d)

    /** Interface classes as class/subclass/protocol, for the debug log. */
    fun interfaces(d: UsbDevice): String =
        (0 until d.interfaceCount).joinToString(" ") { val i = d.getInterface(it); "%02x/%02x/%02x".format(i.interfaceClass, i.interfaceSubclass, i.interfaceProtocol) }

    /** An IPP-USB bridge if the printer exposes that interface (class 7, subclass 1, protocol 4), else null. */
    fun ippBridge(d: UsbDevice): IppUsb? {
        val itf = (0 until d.interfaceCount).map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_PRINTER && it.interfaceSubclass == 1 && it.interfaceProtocol == 4 } ?: return null
        return IppUsb(usb, d, itf)
    }

    /** Shows the system "Allow PrintBridge to access the USB device?" dialog. */
    fun requestPermission(d: UsbDevice, cb: (Boolean) -> Unit) {
        if (usb.hasPermission(d)) { cb(true); return }
        val action = app.packageName + ".USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                runCatching { app.unregisterReceiver(this) }
                cb(usb.hasPermission(d))
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, IntentFilter(action))
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(d, PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName), flags))
    }

    /** Printer class GET_DEVICE_ID. Returns the IEEE 1284 string ("MFG:...;MDL:...;CMD:...;") or null. */
    fun deviceId(d: UsbDevice): String? {
        val itf = printerInterface(d) ?: return null
        val c = usb.openDevice(d) ?: return null
        try {
            c.claimInterface(itf, true)
            val buf = ByteArray(1024)
            val n = c.controlTransfer(0xA1, 0, 0, (itf.id shl 8) or itf.alternateSetting, buf, buf.size, 3000)
            if (n < 2) return null
            val len = Math.min(((buf[0].toInt() and 255) shl 8) or (buf[1].toInt() and 255), n)
            return if (len > 2) String(buf, 2, len - 2, Charsets.US_ASCII) else null
        } finally {
            runCatching { c.releaseInterface(itf) }
            c.close()
        }
    }

    fun describe(d: UsbDevice): String =
        listOfNotNull(runCatching { d.manufacturerName }.getOrNull(), runCatching { d.productName }.getOrNull())
            .joinToString(" ").ifBlank { "USB printer %04x:%04x".format(d.vendorId, d.productId) }

    fun send(d: UsbDevice, input: InputStream, onBytes: (Long) -> Unit) {
        val itf = printerInterface(d) ?: throw IOException("Not a printer-class USB device")
        var outEp: UsbEndpoint? = null
        for (i in 0 until itf.endpointCount) {
            val e = itf.getEndpoint(i)
            if (e.type == UsbConstants.USB_ENDPOINT_XFER_BULK && e.direction == UsbConstants.USB_DIR_OUT) outEp = e
        }
        val ep = outEp ?: throw IOException("Printer has no bulk OUT endpoint")
        val c = usb.openDevice(d) ?: throw IOException("Cannot open USB device (permission denied?)")
        try {
            if (!c.claimInterface(itf, true)) throw IOException("Cannot claim the printer interface")
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf); if (n < 0) break
                var off = 0
                var stalls = 0
                while (off < n) {
                    val w = c.bulkTransfer(ep, buf, off, n - off, 15000)
                    if (w < 0) { if (++stalls > 8) throw IOException("USB transfer stalled (printer offline or out of paper?)"); continue }
                    stalls = 0; off += w
                }
                total += n; onBytes(total)
            }
        } finally {
            runCatching { c.releaseInterface(itf) }
            c.close()
        }
    }
}
