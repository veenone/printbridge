package com.printbridge.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.printbridge.app.core.Duplex
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.core.Paper
import com.printbridge.app.core.PrinterProfile
import com.printbridge.app.core.Protocol
import com.printbridge.app.core.ScaleMode
import com.printbridge.app.doc.DocSession
import com.printbridge.app.doc.DocumentLoader
import com.printbridge.app.driver.DriverPack
import com.printbridge.app.layout.Cell
import com.printbridge.app.layout.Compositor
import com.printbridge.app.layout.LayoutMath
import org.json.JSONObject
import java.util.concurrent.Executors

/** The sheet as it will come out of the printer. Drag moves the content, pinch zooms it. */
class SheetView(ctx: Context) : View(ctx) {
    private var bitmap: Bitmap? = null
    private var cells: List<Cell> = emptyList()
    private val dst = RectF()
    private val paper = Paint().apply { color = Ui.WHITE; setShadowLayer(10f, 0f, 3f, 0x40000000) }
    private val guide = Paint().apply { style = Paint.Style.STROKE; color = Ui.PRIMARY; strokeWidth = 2f; pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f) }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    /** Fractions of one cell the finger moved. */
    var onDrag: ((Float, Float) -> Unit)? = null
    var onPinch: ((Float) -> Unit)? = null
    var onRelease: (() -> Unit)? = null

    private val pinch = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { moved = true; onPinch?.invoke(d.scaleFactor); return true }
    })

    init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

    fun show(b: Bitmap, c: List<Cell>) { bitmap?.takeIf { it !== b }?.recycle(); bitmap = b; cells = c; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        val pad = 24f
        val s = Math.min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        val w = b.width * s; val h = b.height * s
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawRect(dst, paper)
        canvas.drawBitmap(b, null, dst, smooth)
        for (c in cells) canvas.drawRect(dst.left + c.l * s, dst.top + c.t * s, dst.left + c.r * s, dst.top + c.b * s, guide)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        val b = bitmap
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; moved = false }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinch.isInProgress && b != null && cells.isNotEmpty()) {
                val s = dst.width() / b.width
                val dx = (e.x - lastX) / (cells[0].w * s); val dy = (e.y - lastY) / (cells[0].h * s)
                if (Math.abs(dx) + Math.abs(dy) > 0.004f) { moved = true; lastX = e.x; lastY = e.y; onDrag?.invoke(dx, dy) }
            }
            MotionEvent.ACTION_POINTER_UP -> { val k = if (e.actionIndex == 0) 1 else 0; if (k < e.pointerCount) { lastX = e.getX(k); lastY = e.getY(k) } }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (moved) onRelease?.invoke()
        }
        return true
    }
}

/** Preview + layout editor + the Print button. */
class PreviewActivity : Activity() {
    private lateinit var s: DocSession
    private var printer: PrinterProfile? = null
    private var pack: DriverPack? = null
    private lateinit var l: LayoutConfig
    private lateinit var sheetView: SheetView
    private lateinit var pager: TextView
    private lateinit var panel: LinearLayout
    private var sheet = 0
    private var sheetTotal = 1
    @Volatile private var printing = false
    @Volatile private var gen = 0
    private val renderer = Executors.newSingleThreadExecutor()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val session = app.sessions[intent.getStringExtra("session") ?: ""]
        if (session == null) { finish(); return }
        s = session
        printer = app.store.profile(intent.getStringExtra("printer")) ?: app.store.defaultPrinter()
        l = b?.getString("layout")?.let { LayoutConfig.fromJson(JSONObject(it)) }
            ?: intent.getStringExtra("layout")?.let { LayoutConfig.fromJson(JSONObject(it)) }
            ?: printer?.layout?.copy() ?: LayoutConfig()
        constrain()

        val root = Ui.column(this)
        sheetView = SheetView(this)
        sheetView.onDrag = { dx, dy -> l.offsetX = (l.offsetX + dx).coerceIn(-1f, 1f); l.offsetY = (l.offsetY + dy).coerceIn(-1f, 1f); draw() }
        sheetView.onPinch = { f ->
            if (l.scaleMode != ScaleMode.CUSTOM) { l.scaleMode = ScaleMode.CUSTOM; l.scalePct = 100 }
            l.scalePct = Math.round(l.scalePct * f).coerceIn(10, 800); draw()
        }
        sheetView.onRelease = { buildPanel() }
        root.addView(sheetView, Ui.lp(h = 0, weight = 1.15f))

        val nav = Ui.row(this).apply { gravity = Gravity.CENTER }
        nav.addView(Ui.text(this, "◀", 17f, Ui.PRIMARY).apply { setPadding(dp(22), dp(8), dp(22), dp(8)); contentDescription = "Previous sheet"; setOnClickListener { if (sheet > 0) { sheet--; draw() } } })
        pager = Ui.text(this, "", 15f, Ui.MUTED, true).apply { gravity = Gravity.CENTER }
        nav.addView(pager, Ui.lp(dp(170)))
        nav.addView(Ui.text(this, "▶", 17f, Ui.PRIMARY).apply { setPadding(dp(22), dp(8), dp(22), dp(8)); contentDescription = "Next sheet"; setOnClickListener { if (sheet < sheetTotal - 1) { sheet++; draw() } } })
        root.addView(nav)

        panel = Ui.column(this, 12)
        root.addView(ScrollView(this).apply { addView(panel) }, Ui.lp(h = 0, weight = 1f))
        root.addView(LinearLayout(this).apply {
            setPadding(dp(12), dp(8), dp(12), dp(12)); setBackgroundColor(Ui.BG)
            addView(Ui.button(this@PreviewActivity, "Print", true) { print() }, Ui.lp())
        })
        Ui.screen(this, s.title, root, scroll = false)
        buildPanel()
        refresh()
    }

    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); if (::l.isInitialized) out.putString("layout", l.toJson().toString()) }

    override fun onDestroy() {
        super.onDestroy(); gen++; renderer.shutdown()
        if (isFinishing && !printing && ::s.isInitialized) { app.sessions.remove(s.id); val doc = s; app.io.execute { doc.source?.close(); doc.dir.deleteRecursively() } }
    }

    /** Keep the layout inside what the bound driver says the printer can do. */
    private fun constrain() {
        val p = pack(); pack = p
        if (p == null) return
        if (l.paper != Paper.CUSTOM && l.paper !in p.papers) l.paper = p.papers.first()
        LayoutMath.clampMargins(l, p.minMarginMm)
        if (!p.color) l.color = false
        if (!p.duplex) l.duplex = Duplex.OFF
        if (l.dpi != 0 && l.dpi !in p.dpis) l.dpi = 0
        if (l.paper.roll) { l.nUp = 1; l.landscape = false }
    }

    private fun pack(): DriverPack? = printer?.let { app.drivers.get(it.driverId) }

    private fun changed(reflow: Boolean = false) { constrain(); buildPanel(); if (reflow) refresh() else draw() }

    // ---- preview --------------------------------------------------------------------------------

    /** Re-flow HTML-backed documents when paper, orientation or margins changed; then redraw. */
    private fun refresh() {
        if (s.html != null && DocumentLoader.reflowKey(l) != s.reflowKey) {
            gen++
            pager.text = "Re-flowing text…"
            DocumentLoader.reflow(this, s, l.copy()) { err -> if (err != null) toast(err); if (!isFinishing) draw() }
        } else draw()
    }

    private fun draw() {
        val g = ++gen
        val cfg = l.copy()
        renderer.execute {
            if (g != gen) return@execute
            runCatching {
                val src = s.source ?: return@execute
                val pages = LayoutMath.parseRange(cfg.pageRange, src.pageCount)
                if (pages.isEmpty()) { runOnUiThread { if (g == gen) pager.text = "No pages in range" }; return@execute }
                val groups = pages.chunked(if (cfg.paper.roll) 1 else Math.max(1, cfg.nUp))
                val idx = sheet.coerceIn(0, groups.size - 1)
                val first = src.sizePt(groups[idx].first())
                val mm = LayoutMath.paperMm(cfg, first[1] / first[0])
                val dpi = Math.max(24, Math.round(1100f / (Math.max(mm[0], mm[1]) / 25.4f)))
                val bmp = Compositor.sheet(src, groups[idx], cfg, dpi, 0, false)
                val cells = LayoutMath.cells(cfg, bmp.width, bmp.height, dpi)
                runOnUiThread {
                    if (g != gen || isFinishing) { bmp.recycle(); return@runOnUiThread }
                    sheet = idx; sheetTotal = groups.size
                    sheetView.show(bmp, cells)
                    pager.text = "Sheet ${idx + 1} of ${groups.size}" + if (src.pageCount != groups.size) ", ${pages.size} pages" else ""
                }
            }
        }
    }

    // ---- layout editor --------------------------------------------------------------------------

    private fun row(label: String, value: String, onClick: () -> Unit) = panel.addView(Ui.item(this, label, "", value, onClick = onClick))

    private fun buildPanel() {
        panel.removeAllViews()
        val p = pack
        row("Printer", printer?.name ?: "None — tap to add") { pickPrinter() }
        if (p != null) panel.addView(Ui.text(this, "Driver: ${p.name}. Options below are limited to what this printer supports.", 13f, Ui.MUTED).apply { setPadding(dp(4), 0, dp(4), dp(8)) })

        panel.addView(Ui.section(this, "Paper"))
        row("Size", if (l.paper == Paper.CUSTOM) "Custom ${fmt(l.customWmm)} × ${fmt(l.customHmm)} mm" else l.paper.label) {
            val opts = (p?.papers ?: Paper.values().filter { it != Paper.CUSTOM }) + Paper.CUSTOM
            Ui.choose(this, "Paper size", opts.map { it.label }) { i ->
                if (opts[i] == Paper.CUSTOM) Ui.prompt(this, "Custom size in mm (width x height)", "${fmt(l.customWmm)} x ${fmt(l.customHmm)}") { t ->
                    val n = Regex("[0-9.]+").findAll(t).mapNotNull { it.value.toFloatOrNull() }.toList()
                    if (n.size >= 2 && n[0] in 20f..1200f && n[1] in 20f..3000f) { l.paper = Paper.CUSTOM; l.customWmm = n[0]; l.customHmm = n[1]; changed(true) } else toast("Enter two numbers, for example 100 x 150")
                } else { l.paper = opts[i]; changed(true) }
            }
        }
        if (!l.paper.roll) row("Orientation", if (l.landscape) "Landscape" else "Portrait") { l.landscape = !l.landscape; changed(true) }
        row("Margins (mm)", "L ${fmt(l.marginL)}  T ${fmt(l.marginT)}  R ${fmt(l.marginR)}  B ${fmt(l.marginB)}") {
            Ui.prompt(this, "Margins in mm: left, top, right, bottom", "${fmt(l.marginL)}, ${fmt(l.marginT)}, ${fmt(l.marginR)}, ${fmt(l.marginB)}", "One number sets all four") { t ->
                val n = Regex("[0-9.]+").findAll(t).mapNotNull { it.value.toFloatOrNull() }.toList()
                when (n.size) {
                    1 -> { l.marginL = n[0]; l.marginT = n[0]; l.marginR = n[0]; l.marginB = n[0] }
                    4 -> { l.marginL = n[0]; l.marginT = n[1]; l.marginR = n[2]; l.marginB = n[3] }
                    else -> { toast("Enter one number or four"); return@prompt }
                }
                val before = l.copy(); changed(true)
                if (before != l) toast("Margins raised to this printer's minimum")
            }
        }

        panel.addView(Ui.section(this, "Content"))
        if (!l.paper.roll) row("Pages per sheet", "${l.nUp}") {
            val o = listOf(1, 2, 4, 6, 9); Ui.choose(this, "Pages per sheet", o.map { "$it" }) { l.nUp = o[it]; sheet = 0; changed() }
        }
        row("Scale", when (l.scaleMode) { ScaleMode.FIT -> "Fit to page"; ScaleMode.FILL -> "Fill page (crop)"; ScaleMode.ACTUAL -> "Actual size"; ScaleMode.CUSTOM -> "${l.scalePct}%" }) {
            Ui.choose(this, "Scale", listOf("Fit to page", "Fill page (crop)", "Actual size", "Custom percentage…")) { i ->
                when (i) {
                    0 -> { l.scaleMode = ScaleMode.FIT; changed() }
                    1 -> { l.scaleMode = ScaleMode.FILL; changed() }
                    2 -> { l.scaleMode = ScaleMode.ACTUAL; changed() }
                    3 -> Ui.prompt(this, "Scale in % of fit-to-page", "${l.scalePct}", number = true) { t -> t.toIntOrNull()?.let { l.scaleMode = ScaleMode.CUSTOM; l.scalePct = it.coerceIn(10, 800); changed() } }
                }
            }
        }
        val centred = l.offsetX == 0f && l.offsetY == 0f
        row("Position", if (centred) "Centred" else "Moved — tap to centre") { l.offsetX = 0f; l.offsetY = 0f; changed() }
        if (!l.paper.roll) row("Auto-rotate to fit", if (l.autoRotate) "On" else "Off") { l.autoRotate = !l.autoRotate; changed() }
        row("Page range", l.pageRange.ifBlank { "All" }) {
            Ui.prompt(this, "Pages to print", l.pageRange, "e.g. 1-3, 5, 8-   (blank = all)") { l.pageRange = it; sheet = 0; changed() }
        }
        panel.addView(Ui.text(this, "Tip: drag the preview to move the content, pinch to zoom. Dashed lines show the printable area.", 13f, Ui.MUTED).apply { setPadding(dp(4), 0, dp(4), dp(4)) })

        panel.addView(Ui.section(this, "Output"))
        row("Colour", if (l.color) "Colour" else "Black and white") {
            if (p != null && !p.color) toast("This printer's driver is black-and-white only") else { l.color = !l.color; changed() }
        }
        row("Quality", if (l.dpi == 0) "Auto" else "${l.dpi} dpi") {
            val o = listOf(0) + (p?.dpis ?: listOf(150, 300, 600))
            Ui.choose(this, "Quality", o.map { if (it == 0) "Auto" else "$it dpi" }) { l.dpi = o[it]; changed() }
        }
        row("Copies", "${l.copies}") { Ui.prompt(this, "Copies", "${l.copies}", number = true) { t -> t.toIntOrNull()?.let { l.copies = it.coerceIn(1, 99); changed() } } }
        if (p?.duplex != false && !l.paper.roll) row("Two-sided", when (l.duplex) { Duplex.OFF -> "Off"; Duplex.LONG_EDGE -> "Flip on long edge"; Duplex.SHORT_EDGE -> "Flip on short edge" }) {
            Ui.choose(this, "Two-sided", listOf("Off", "Flip on long edge", "Flip on short edge")) { l.duplex = Duplex.values()[it]; changed() }
        }
        if (printer != null) panel.addView(Ui.button(this, "Save this layout as the printer's default") {
            printer?.let { it.layout = l.copy(copies = 1, pageRange = "", offsetX = 0f, offsetY = 0f); app.store.putProfile(it); toast("Saved for ${it.name}") }
        }, Ui.lp(t = dp(6)))
    }

    private fun fmt(f: Float): String = if (f == Math.rint(f.toDouble()).toFloat()) f.toInt().toString() else "%.1f".format(f)

    private fun pickPrinter() {
        val all = app.store.profiles()
        Ui.choose(this, "Printer", all.map { it.name } + "Manage printers…") { i ->
            if (i >= all.size) startActivity(Intent(this, PrintersActivity::class.java))
            else { printer = all[i]; l = all[i].layout.copy(copies = l.copies, pageRange = l.pageRange); sheet = 0; changed(true) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::s.isInitialized && printer == null) app.store.defaultPrinter()?.let { printer = it; l = it.layout.copy(); changed(true) }
    }

    // ---- print ----------------------------------------------------------------------------------

    private fun print() {
        val p = printer ?: run { Ui.info(this, "No printer", "Add a printer first."); return }
        val go = {
            val prog = Ui.Progress(this, "Starting…")
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val cfg = l.copy()
            printing = true
            app.io.execute {
                val r = app.engine.print(s, p, cfg) { msg, f -> runOnUiThread { prog.set(msg, f) } }
                printing = false
                runOnUiThread {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    prog.dismiss()
                    Ui.info(this, if (r.ok) "Sent to ${p.name}" else "Printing failed", r.message)
                }
            }
        }
        if (p.protocol == Protocol.USB) {
            val d = app.usb.find(p.usbVid, p.usbPid) ?: run { Ui.info(this, "USB printer not connected", "Plug the printer into the phone with a USB-OTG cable and try again."); return }
            app.usb.requestPermission(d) { ok -> if (ok) go() else Ui.info(this, "USB", "Permission to use the printer was not granted.") }
        } else go()
    }
}
