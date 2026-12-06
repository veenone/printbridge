package com.printbridge.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.printbridge.app.App
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.doc.DocSession

val Context.app: App get() = applicationContext as App
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

/** Small hand-rolled view kit so the app has no UI library dependency. */
object Ui {
    const val PRIMARY = 0xFF1F5FBF.toInt()
    const val TEXT = 0xFF1B1F24.toInt()
    const val MUTED = 0xFF667085.toInt()
    const val BG = 0xFFF3F5F8.toInt()
    const val LINE = 0xFFD9DEE5.toInt()
    const val GOOD = 0xFF1B7F4B.toInt()
    const val BAD = 0xFFB3261E.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()

    fun shape(ctx: Context, color: Int, radius: Int = 12, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = ctx.dp(radius).toFloat()
        if (stroke != 0) setStroke(ctx.dp(1), stroke)
    }

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f,
           l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }

    fun column(ctx: Context, pad: Int = 0): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = ctx.dp(pad); setPadding(p, p, p, p)
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun text(ctx: Context, s: CharSequence, sp: Float = 14f, color: Int = TEXT, bold: Boolean = false): TextView = TextView(ctx).apply {
        text = s; textSize = sp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun button(ctx: Context, s: String, primary: Boolean = false, onClick: () -> Unit): TextView = text(ctx, s, 15f, if (primary) WHITE else PRIMARY, true).apply {
        gravity = Gravity.CENTER
        background = shape(ctx, if (primary) PRIMARY else WHITE, 10, if (primary) 0 else PRIMARY)
        setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(12))
        isClickable = true; isFocusable = true
        minHeight = ctx.dp(48)
        setOnClickListener { onClick() }
    }

    fun card(ctx: Context): LinearLayout = column(ctx, 14).apply { background = shape(ctx, WHITE, 14, LINE) }

    fun section(ctx: Context, s: String): TextView = text(ctx, s.uppercase(), 12f, MUTED, true).apply { setPadding(ctx.dp(4), ctx.dp(14), 0, ctx.dp(6)) }

    /** A tappable "label ........ value" line used for lists and settings. */
    fun item(ctx: Context, title: CharSequence, subtitle: CharSequence = "", trailing: CharSequence = "", onClick: (() -> Unit)? = null): LinearLayout {
        val r = row(ctx)
        r.background = shape(ctx, WHITE, 12, LINE)
        r.setPadding(ctx.dp(14), ctx.dp(11), ctx.dp(14), ctx.dp(11))
        r.minimumHeight = ctx.dp(52)
        val c = column(ctx)
        c.addView(text(ctx, title, 15f, TEXT, true))
        if (subtitle.isNotEmpty()) c.addView(text(ctx, subtitle, 13f, MUTED))
        r.addView(c, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing.isNotEmpty()) r.addView(text(ctx, trailing, 14f, PRIMARY, true).apply { gravity = Gravity.END; maxWidth = ctx.dp(190) })
        if (onClick != null) { r.isClickable = true; r.isFocusable = true; r.setOnClickListener { onClick() } }
        r.layoutParams = lp(b = ctx.dp(8))
        return r
    }

    /** Standard page: title bar with back arrow, optional action, then content (scrolling unless told otherwise). */
    fun screen(a: Activity, title: String, content: View, scroll: Boolean = true, back: Boolean = true,
               actionText: String? = null, action: (() -> Unit)? = null) {
        val root = column(a)
        root.setBackgroundColor(BG)
        val bar = row(a)
        bar.setBackgroundColor(PRIMARY)
        bar.setPadding(a.dp(if (back) 4 else 16), a.dp(6), a.dp(8), a.dp(6))
        bar.minimumHeight = a.dp(56)
        if (back) bar.addView(text(a, "‹", 30f, WHITE).apply {
            setPadding(a.dp(14), 0, a.dp(14), a.dp(4)); contentDescription = "Back"
            isClickable = true; setOnClickListener { a.finish() }
        })
        bar.addView(text(a, title, 19f, WHITE, true).apply { maxLines = 1 }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (actionText != null && action != null) bar.addView(text(a, actionText, 15f, WHITE, true).apply {
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10)); isClickable = true; setOnClickListener { action() }
        })
        root.addView(bar)
        if (scroll) root.addView(ScrollView(a).apply { addView(content); isFillViewport = true }, lp(h = 0, weight = 1f))
        else root.addView(content, lp(h = 0, weight = 1f))
        a.window.statusBarColor = 0xFF184C99.toInt()
        a.setContentView(root)
    }

    class Progress(a: Activity, msg: String) {
        private val label = text(a, msg, 15f)
        private val dialog: AlertDialog
        init {
            val r = row(a); val p = a.dp(22)
            r.setPadding(p, p, p, p)
            r.addView(ProgressBar(a), lp(a.dp(36), a.dp(36), r = a.dp(18)))
            r.addView(label)
            dialog = AlertDialog.Builder(a).setView(r).setCancelable(false).create()
            runCatching { dialog.show() }
        }
        fun set(msg: String) { label.text = msg }
        fun dismiss() { runCatching { dialog.dismiss() } }
    }

    fun choose(a: Activity, title: String, items: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(a).setTitle(title).setItems(items.toTypedArray()) { _, i -> onPick(i) }.show()
    }

    fun prompt(a: Activity, title: String, initial: String, hint: String = "", number: Boolean = false, onOk: (String) -> Unit) {
        val e = EditText(a).apply {
            setText(initial); this.hint = hint; setSingleLine()
            if (number) inputType = InputType.TYPE_CLASS_NUMBER
            setSelection(text.length)
        }
        val box = FrameLayout(a); val p = a.dp(20)
        box.setPadding(p, a.dp(8), p, 0); box.addView(e)
        AlertDialog.Builder(a).setTitle(title).setView(box)
            .setPositiveButton("OK") { _, _ -> onOk(e.text.toString().trim()) }
            .setNegativeButton("Cancel", null).show()
    }

    fun info(a: Activity, title: String, msg: String) {
        if (a.isFinishing) return
        runCatching { AlertDialog.Builder(a).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show() }
    }

    fun confirm(a: Activity, msg: String, ok: String = "OK", onYes: () -> Unit) {
        AlertDialog.Builder(a).setMessage(msg).setPositiveButton(ok) { _, _ -> onYes() }.setNegativeButton("Cancel", null).show()
    }
}

/** Shared "load a document, then show the preview" step used by every source. */
object Flow {
    fun defaultLayout(ctx: Context): LayoutConfig = ctx.app.store.defaultPrinter()?.layout?.copy() ?: LayoutConfig()

    fun load(a: Activity, printerId: String? = null, layout: LayoutConfig? = null, start: ((DocSession?, String?) -> Unit) -> Unit) {
        val p = Ui.Progress(a, "Preparing document…")
        start { s, err ->
            p.dismiss()
            if (a.isFinishing) return@start
            if (s == null) { Ui.info(a, "Cannot open this", err ?: "Unknown error"); return@start }
            val i = Intent(a, PreviewActivity::class.java).putExtra("session", s.id)
            if (printerId != null) i.putExtra("printer", printerId)
            if (layout != null) i.putExtra("layout", layout.toJson().toString())
            a.startActivity(i)
        }
    }
}
