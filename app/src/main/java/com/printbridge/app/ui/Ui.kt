package com.printbridge.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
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
import com.printbridge.app.core.DebugLog
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.doc.DocSession

val Context.app: App get() = applicationContext as App
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

/**
 * Small hand-rolled view kit so the app has no UI library dependency.
 * Palette: Hallmark "ultraviolet" (lavender paper, ink, one violet accent). GOOD and BAD stay as the only
 * functional colours, for success and failure feedback.
 */
object Ui {
    const val PRIMARY = 0xFF6B2AE3.toInt()      // accent: filled controls, links, progress
    const val ACCENT_SOFT = 0xFFD4C7FF.toInt()  // ripple, selected states
    const val TEXT = 0xFF131019.toInt()         // ink
    const val MUTED = 0xFF5C5270.toInt()        // labels, captions, helper text
    const val BG = 0xFFF0ECFA.toInt()           // paper
    const val SURFACE = 0xFFE7E1F6.toInt()      // paper-2: cards and rows are a step darker, no border
    const val LINE = 0xFFCEC5E1.toInt()         // hairline rules
    const val GOOD = 0xFF1B7F4B.toInt()
    const val BAD = 0xFFB3261E.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()

    fun shape(ctx: Context, color: Int, radius: Int = 12, stroke: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(color); cornerRadius = ctx.dp(radius).toFloat()
        if (stroke != 0) setStroke(ctx.dp(1), stroke)
    }

    /** Touch feedback for any tappable surface: a violet wash that shows the press has landed. */
    fun pressable(base: Drawable): Drawable = RippleDrawable(ColorStateList.valueOf(ACCENT_SOFT), base, null)

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f,
           l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }

    fun column(ctx: Context, pad: Int = 0): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = ctx.dp(pad); setPadding(p, p, p, p)
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    fun text(ctx: Context, s: CharSequence, sp: Float = 15f, color: Int = TEXT, bold: Boolean = false): TextView = TextView(ctx).apply {
        text = s; textSize = sp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** Controls are lowercase pills: a filled accent one for the main action, an outlined one for the rest. */
    fun button(ctx: Context, s: String, primary: Boolean = false, onClick: () -> Unit): TextView = text(ctx, s.lowercase(), 15f, if (primary) WHITE else PRIMARY, true).apply {
        gravity = Gravity.CENTER
        background = pressable(shape(ctx, if (primary) PRIMARY else BG, 24, if (primary) 0 else PRIMARY))
        setPadding(ctx.dp(20), ctx.dp(12), ctx.dp(20), ctx.dp(12))
        isClickable = true; isFocusable = true
        minHeight = ctx.dp(48)
        setOnClickListener { onClick() }
    }

    fun card(ctx: Context): LinearLayout = column(ctx, 14).apply { background = shape(ctx, SURFACE, 16) }

    /** Group label: sentence case, muted, untracked. Never capitals. */
    fun section(ctx: Context, s: String): TextView = text(ctx, s, 13f, MUTED, true).apply { setPadding(ctx.dp(4), ctx.dp(16), 0, ctx.dp(6)) }

    /** A tappable "label ........ value" line used for lists and settings. */
    fun item(ctx: Context, title: CharSequence, subtitle: CharSequence = "", trailing: CharSequence = "", trailingColor: Int = PRIMARY, onClick: (() -> Unit)? = null): LinearLayout {
        val r = row(ctx)
        r.background = shape(ctx, SURFACE, 16)
        r.setPadding(ctx.dp(16), ctx.dp(12), ctx.dp(16), ctx.dp(12))
        r.minimumHeight = ctx.dp(56)
        val c = column(ctx)
        c.addView(text(ctx, title, 17f, TEXT, true))
        if (subtitle.isNotEmpty()) c.addView(text(ctx, subtitle, 13f, MUTED))
        r.addView(c, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (trailing.isNotEmpty()) r.addView(text(ctx, trailing, 15f, trailingColor, true).apply { gravity = Gravity.END; maxWidth = ctx.dp(190) })
        if (onClick != null) { r.background = pressable(r.background); r.isClickable = true; r.isFocusable = true; r.setOnClickListener { onClick() } }
        r.layoutParams = lp(b = ctx.dp(8))
        return r
    }

    /** Standard page: title bar with back arrow, optional action, then content (scrolling unless told otherwise). */
    fun screen(a: Activity, title: String, content: View, scroll: Boolean = true, back: Boolean = true,
               actionText: String? = null, action: (() -> Unit)? = null) {
        val root = column(a)
        root.setBackgroundColor(BG)
        val bar = row(a)
        bar.setBackgroundColor(BG)
        bar.setPadding(a.dp(if (back) 4 else 16), a.dp(6), a.dp(8), a.dp(6))
        bar.minimumHeight = a.dp(56)
        if (back) bar.addView(text(a, "‹", 30f, TEXT).apply {
            setPadding(a.dp(14), 0, a.dp(14), a.dp(4)); contentDescription = "Back"
            isClickable = true; isFocusable = true; background = pressable(GradientDrawable()); setOnClickListener { a.finish() }
        })
        bar.addView(text(a, title.lowercase(), 20f, TEXT, true).apply { maxLines = 1 }, lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (actionText != null && action != null) bar.addView(text(a, actionText.lowercase(), 15f, PRIMARY, true).apply {
            setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10)); isClickable = true; isFocusable = true
            background = pressable(GradientDrawable()); setOnClickListener { action() }
        })
        root.addView(bar)
        root.addView(View(a).apply { setBackgroundColor(LINE) }, lp(h = a.dp(1)))
        if (scroll) root.addView(ScrollView(a).apply { addView(content); isFillViewport = true }, lp(h = 0, weight = 1f))
        else root.addView(content, lp(h = 0, weight = 1f))
        a.window.statusBarColor = BG
        // Dark status-bar icons on the light paper.
        a.window.decorView.systemUiVisibility = a.window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        a.setContentView(root)
    }

    class Progress(a: Activity, msg: String) {
        private val label = text(a, msg, 15f)
        private val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; isIndeterminate = true }
        private val dialog: AlertDialog
        init {
            val c = column(a, 24)
            c.addView(label)
            c.addView(bar, lp(h = a.dp(6), t = a.dp(16)))
            dialog = AlertDialog.Builder(a).setView(c).setCancelable(false).create()
            runCatching { dialog.show() }
        }
        /** `fraction` (0..1) moves the bar to a known place; a negative one keeps it sweeping with no known end. */
        fun set(msg: String, fraction: Float = -1f) {
            label.text = msg
            bar.isIndeterminate = fraction < 0f
            if (fraction >= 0f) bar.progress = (fraction.coerceAtMost(1f) * 100).toInt()
        }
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
        DebugLog.log(a, "flow: preparing document")
        start { s, err ->
            DebugLog.log(a, "flow: ${if (s == null) "failed: $err" else "ready, session ${s.id}"}")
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
