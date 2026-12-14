package com.printbridge.app.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import com.printbridge.app.core.Connection
import com.printbridge.app.core.DebugLog
import com.printbridge.app.core.Paper
import com.printbridge.app.core.PrinterProfile
import com.printbridge.app.core.Protocol
import com.printbridge.app.doc.DocumentLoader
import com.printbridge.app.doc.Html
import com.printbridge.app.driver.DeviceIdentity
import com.printbridge.app.driver.DriverPack
import com.printbridge.app.layout.LayoutMath
import com.printbridge.app.net.Discovery
import com.printbridge.app.net.FoundPrinter
import com.printbridge.app.print.Detector

/** Saved printers, live discovery (Wi-Fi / Ethernet via mDNS, USB via the host port) and the add-printer flow. */
class PrintersActivity : Activity() {
    private lateinit var list: LinearLayout
    private lateinit var discovery: Discovery
    private val found = LinkedHashMap<String, FoundPrinter>()
    private val usbEvents = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { render() } }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        discovery = Discovery(this, app.binder)
        list = Ui.column(this, 16)
        Ui.screen(this, "Printers", list, actionText = "Add by IP") { addByIp() }
    }

    override fun onResume() {
        super.onResume()
        found.clear()
        discovery.start { f -> runOnUiThread {
            val old = found[f.host]
            if (old == null || rank(f.protocol) < rank(old.protocol)) { found[f.host] = if (f.identity == null && old?.identity != null) f.copy(identity = old.identity) else f; render() }
        } }
        val filter = IntentFilter().apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED); addAction(UsbManager.ACTION_USB_DEVICE_DETACHED) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbEvents, filter, Context.RECEIVER_EXPORTED) else registerReceiver(usbEvents, filter)
        render()
    }

    override fun onPause() { super.onPause(); discovery.stop(); runCatching { unregisterReceiver(usbEvents) } }

    private fun rank(p: Protocol) = when (p) { Protocol.IPP -> 0; Protocol.IPPS -> 1; Protocol.RAW -> 2; Protocol.LPR -> 3; Protocol.USB -> 4 }

    private fun render() {
        list.removeAllViews()
        val saved = app.store.profiles()
        val def = app.store.defaultPrinter()?.id
        list.addView(Ui.section(this, "Saved"))
        if (saved.isEmpty()) list.addView(Ui.text(this, "Nothing saved yet. Pick a printer below.", 15f, Ui.MUTED).apply { setPadding(dp(4), 0, 0, dp(8)) })
        for (p in saved) {
            val driver = app.drivers.get(p.driverId)?.name ?: if (p.protocol == Protocol.IPP || p.protocol == Protocol.IPPS) "Driver chosen by printer" else "No driver"
            list.addView(Ui.item(this, p.name, "${p.connection.name.lowercase().replaceFirstChar { it.uppercase() }}, ${p.address()}\n$driver",
                if (p.id == def) "Default" else "") { menu(p) })
        }

        list.addView(Ui.section(this, "USB"))
        val usb = app.usb.printers().filter { d -> saved.none { it.protocol == Protocol.USB && it.usbVid == d.vendorId && it.usbPid == d.productId } }
        if (usb.isEmpty()) list.addView(Ui.text(this, "Connect a printer with a USB-OTG cable and it appears here.", 15f, Ui.MUTED).apply { setPadding(dp(4), 0, 0, dp(8)) })
        for (d in usb) list.addView(Ui.item(this, app.usb.describe(d), "USB %04x:%04x".format(d.vendorId, d.productId), "Add") { setupUsb(d) })

        val net = if (app.binder.has(Connection.ETHERNET) && app.binder.activeTransport() == Connection.ETHERNET) "Ethernet" else "Wi-Fi"
        list.addView(Ui.section(this, "Found on $net"))
        val fresh = found.values.filter { f -> saved.none { it.host == f.host } }
        if (fresh.isEmpty()) list.addView(Ui.text(this, "Searching… The printer must be on the same network. If it does not show up, use Add by IP.", 15f, Ui.MUTED).apply { setPadding(dp(4), 0, 0, dp(8)) })
        for (f in fresh) list.addView(Ui.item(this, f.name, "${f.protocol}, ${f.host}:${f.port}" + (f.identity?.let { "\n" + it.display } ?: ""), "Add") { setupNetwork(f) })
    }

    // ---- add flows ------------------------------------------------------------------------------

    private fun setupNetwork(f: FoundPrinter) {
        val p = PrinterProfile(name = f.name, connection = f.connection, protocol = f.protocol, host = f.host, port = f.port, path = f.path)
        val prog = Ui.Progress(this, "Reading printer identity…")
        app.io.execute { detectAndSave(p, f.identity, prog, isNew = true) }
    }

    private fun setupUsb(d: UsbDevice) {
        app.usb.requestPermission(d) { ok ->
            if (!ok) { Ui.info(this, "USB", "Permission to use the USB printer was not granted."); return@requestPermission }
            val p = PrinterProfile(name = app.usb.describe(d), connection = Connection.USB, protocol = Protocol.USB, usbVid = d.vendorId, usbPid = d.productId)
            val prog = Ui.Progress(this, "Reading device identifier…")
            app.io.execute { detectAndSave(p, null, prog, isNew = true) }
        }
    }

    private fun addByIp() {
        Ui.prompt(this, "Printer IP address or host name", "", "192.168.1.50") { host ->
            if (host.isBlank()) return@prompt
            val go = { conn: Connection ->
                val prog = Ui.Progress(this, "Probing $host…")
                app.io.execute {
                    val p = PrinterProfile(name = host, connection = conn, host = host)
                    // Try the richest protocol first: IPP tells us everything, RAW answers PJL, LPD is the last resort.
                    val probes = listOf(Triple(Protocol.IPP, 631, "ipp/print"), Triple(Protocol.IPP, 631, "ipp"), Triple(Protocol.IPP, 631, ""),
                        Triple(Protocol.RAW, 9100, ""), Triple(Protocol.LPR, 515, "lp"))
                    var hit = false
                    for ((proto, port, path) in probes) {
                        p.protocol = proto; p.port = port; p.path = path
                        val ok = if (proto == Protocol.IPP) runCatching { Detector.ipp(app, p) }.isSuccess
                                 else runCatching { app.binder.socket(conn, host, port, 2500).close() }.isSuccess
                        if (ok) { hit = true; break }
                    }
                    if (!hit) runOnUiThread { prog.dismiss(); Ui.info(this, "No printer found", "$host did not answer on IPP (631), RAW (9100) or LPD (515). Check the address and that the phone is on the same network.") }
                    else detectAndSave(p, null, prog, isNew = true)
                }
            }
            if (app.binder.has(Connection.ETHERNET) && app.binder.has(Connection.WIFI))
                Ui.choose(this, "Reach the printer over", listOf("Wi-Fi", "Ethernet")) { go(if (it == 1) Connection.ETHERNET else Connection.WIFI) }
            else go(app.binder.activeTransport())
        }
    }

    /** Device identifier -> driver catalog -> download -> bind to the profile. Runs on a worker thread. */
    private fun detectAndSave(p: PrinterProfile, hint: DeviceIdentity?, prog: Ui.Progress, isNew: Boolean) {
        val notes = ArrayList<String>()
        var id = hint
        try {
            when (p.protocol) {
                Protocol.IPP, Protocol.IPPS -> {
                    val got = Detector.ipp(app, p).first
                    id = if (got.mdl.isBlank() && hint != null) DeviceIdentity(hint.mfg, hint.mdl, (hint.cmd + got.cmd).distinct(), hint.raw) else got
                }
                Protocol.RAW -> Detector.raw(app, p.connection, p.host, p.port)?.let { got -> id = if (hint != null) DeviceIdentity(hint.mfg.ifBlank { got.mfg }, hint.mdl.ifBlank { got.mdl }, (hint.cmd + got.cmd).distinct(), hint.raw) else got }
                Protocol.USB -> app.usb.find(p.usbVid, p.usbPid)?.let { d ->
                    id = app.usb.deviceId(d)?.let { DeviceIdentity.parse1284(it) } ?: DeviceIdentity.fromProduct(app.usb.describe(d))
                }
                Protocol.LPR -> {}
            }
        } catch (e: Exception) { notes += "Could not query the printer: ${e.message}" }
        val identity = id ?: DeviceIdentity("", "", emptyList(), "")
        runOnUiThread { prog.set("Looking for a driver…") }
        val res = app.drivers.resolve(identity, app.catalogUrl())
        p.deviceId = identity.raw; p.make = identity.mfg; p.model = identity.mdl
        if (isNew && identity.display != "Unknown printer" && (p.name.isBlank() || p.name == p.host)) p.name = identity.display
        res.pack?.let { bind(p, it) } ?: run { p.driverId = "" }
        app.store.putProfile(p)
        if (app.store.setting("defaultPrinter").isBlank()) app.store.putSetting("defaultPrinter", p.id)
        val ipp = p.protocol == Protocol.IPP || p.protocol == Protocol.IPPS
        runOnUiThread {
            prog.dismiss(); render()
            val text = (res.log + notes).joinToString("\n\n")
            if (res.pack == null && !ipp) {
                Ui.info(this, "Printer saved, driver needed", "$text\n\nPick a driver by hand from the printer's menu if you know its language (PCL, PostScript, ESC/POS).")
            } else Ui.info(this, if (isNew) "Printer added" else "Driver updated", text)
        }
    }

    /** Apply the driver's capabilities to the printer's default layout. */
    private fun bind(p: PrinterProfile, pack: DriverPack) {
        p.driverId = pack.id
        val l = p.layout
        if (l.paper !in pack.papers && l.paper != Paper.CUSTOM) l.paper = pack.papers.first()
        if (l.paper.roll) { l.marginL = 0f; l.marginT = 1f; l.marginR = 0f; l.marginB = 1f; l.nUp = 1; l.landscape = false }
        LayoutMath.clampMargins(l, pack.minMarginMm)
        if (!pack.color) l.color = false
        if (l.dpi !in pack.dpis) l.dpi = 0
    }

    // ---- saved printer menu ---------------------------------------------------------------------

    private fun menu(p: PrinterProfile) {
        Ui.choose(this, p.name, listOf("Use as default", "Detect driver again", "Choose driver by hand", "Print test page", "Rename", "Delete")) { i ->
            when (i) {
                0 -> { app.store.putSetting("defaultPrinter", p.id); render() }
                1 -> redetect(p)
                2 -> {
                    val all = app.drivers.all()
                    Ui.choose(this, "Driver", all.map { "${it.name}  (${it.language.name})" }) { k -> bind(p, all[k]); app.store.putProfile(p); render() }
                }
                3 -> testPage(p)
                4 -> Ui.prompt(this, "Printer name", p.name) { if (it.isNotBlank()) { p.name = it; app.store.putProfile(p); render() } }
                5 -> Ui.confirm(this, "Delete ${p.name}?", "Delete") { app.store.deleteProfile(p.id); render() }
            }
        }
    }

    private fun redetect(p: PrinterProfile) {
        val start = { val prog = Ui.Progress(this, "Reading printer identity…"); app.io.execute { detectAndSave(p, p.deviceId.takeIf { it.isNotBlank() }?.let { DeviceIdentity.parse1284(it) }, prog, isNew = false) } }
        if (p.protocol == Protocol.USB) {
            val d = app.usb.find(p.usbVid, p.usbPid) ?: run { Ui.info(this, "USB", "Connect the printer first."); return }
            app.usb.requestPermission(d) { ok -> if (ok) start() else Ui.info(this, "USB", "Permission was not granted.") }
        } else start()
    }

    /** USB test: sends the Windows driver's own capture of a 10 cm black square, unchanged. Checks the link and paper feed. */
    private fun usbRawTest(p: PrinterProfile) {
        val d = app.usb.find(p.usbVid, p.usbPid) ?: return Ui.info(this, "USB", "Connect the printer first.")
        if (!app.usb.hasPermission(d)) return Ui.info(this, "USB", "Tap the printer once to allow USB access, then try again.")
        DebugLog.log(this, "usb raw test: driver capture black-square.prn")
        val prog = Ui.Progress(this, "Sending driver test…")
        app.io.execute {
            val err = runCatching { assets.open("usb-test/black-square.prn").use { app.usb.send(d, it) { } } }.exceptionOrNull()
            runOnUiThread {
                prog.dismiss()
                DebugLog.log(this, "usb raw test: " + (err?.toString() ?: "sent"))
                Ui.info(this, "USB test", err?.message ?: "Sent. Check the paper: a 10 cm black square should print.")
            }
        }
    }

    private fun testPage(p: PrinterProfile) {
        if (p.protocol == Protocol.USB) return usbRawTest(p)
        DebugLog.log(this, "test page: ${p.name}, ${p.protocol}, driver '${p.driverId}'")
        val pack = app.drivers.get(p.driverId)
        val rows = listOf("Printer" to p.name, "Address" to p.address(), "Connection" to p.connection.name, "Device ID" to p.deviceId.ifBlank { "not reported" },
            "Driver" to (pack?.let { "${it.name} v${it.version} (${it.language.name})" } ?: "chosen by printer"))
        val html = Html.page("<h1>PrintBridge test page</h1><p>If you can read this, the connection, driver and layout are working.</p><table>" +
            rows.joinToString("") { "<tr><th>${Html.esc(it.first)}</th><td>${Html.esc(it.second)}</td></tr>" } + "</table>" +
            "<p>Grey ramp:</p><table><tr>" + (0..10).joinToString("") { "<td style=\"background:rgb(${it * 25},${it * 25},${it * 25});width:8%;height:24pt\"></td>" } + "</tr></table>" +
            "<p>Colour:</p><table><tr>" + listOf("#e53935", "#fb8c00", "#fdd835", "#43a047", "#1e88e5", "#8e24aa").joinToString("") { "<td style=\"background:$it;width:16%;height:24pt\"></td>" } + "</tr></table>" +
            "<p style=\"border:1px solid #000;padding:6pt\">This box should have an even border on all four sides. If one side is cut off, increase that margin in the layout editor.</p>")
        Flow.load(this, p.id) { cb -> DocumentLoader.openHtml(this, html, "Test page", p.layout.copy(), cb) }
    }
}
