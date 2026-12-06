package com.printbridge.app.layout

import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.core.Paper
import com.printbridge.app.core.ScaleMode

class Cell(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w: Float get() = r - l
    val h: Float get() = b - t
}

/** Where one source page lands on the sheet (sheet pixels). `rotated` = draw the source turned 90 degrees clockwise. */
class Placement(val l: Float, val t: Float, val w: Float, val h: Float, val rotated: Boolean, val cell: Cell)

/** Pure geometry behind the layout editor. No Android types, so it is unit-testable on a desktop JVM. */
object LayoutMath {
    fun mmToPx(mm: Float, dpi: Int): Float = mm / 25.4f * dpi

    /** Paper size in mm as the user sees it (already swapped for landscape). Roll paper height follows the content. */
    fun paperMm(c: LayoutConfig, contentAspect: Float = 1.4142f): FloatArray {
        if (c.paper.roll) {
            val contentW = Math.max(1f, c.paper.wMm - c.marginL - c.marginR)
            return floatArrayOf(c.paper.wMm, contentW * contentAspect + c.marginT + c.marginB)
        }
        val w = if (c.paper == Paper.CUSTOM) c.customWmm else c.paper.wMm
        val h = if (c.paper == Paper.CUSTOM) c.customHmm else c.paper.hMm
        return if (c.landscape) floatArrayOf(Math.max(w, h), Math.min(w, h)) else floatArrayOf(Math.min(w, h), Math.max(w, h))
    }

    /** Sheet size in pixels. For roll printers the width is forced to the head width in dots. */
    fun sheetPx(c: LayoutConfig, dpi: Int, contentAspect: Float = 1.4142f, rollDots: Int = 0): IntArray {
        val mm = paperMm(c, contentAspect)
        var w = Math.round(mmToPx(mm[0], dpi))
        var h = Math.round(mmToPx(mm[1], dpi))
        if (c.paper.roll && rollDots > 0) { h = Math.round(h * (rollDots.toFloat() / w)); w = rollDots }
        return intArrayOf(Math.max(8, w), Math.max(8, h))
    }

    fun grid(nUp: Int, landscapeSheet: Boolean): IntArray = when (nUp) {
        2 -> if (landscapeSheet) intArrayOf(2, 1) else intArrayOf(1, 2)
        4 -> intArrayOf(2, 2)
        6 -> if (landscapeSheet) intArrayOf(3, 2) else intArrayOf(2, 3)
        9 -> intArrayOf(3, 3)
        else -> intArrayOf(1, 1)
    }

    /** Printable cells inside the margins, left-to-right then top-to-bottom. */
    fun cells(c: LayoutConfig, sheetW: Int, sheetH: Int, dpi: Int): List<Cell> {
        val scale = if (c.paper.roll) sheetW / mmToPx(c.paper.wMm, dpi) else 1f
        val l = mmToPx(c.marginL, dpi) * scale
        val t = mmToPx(c.marginT, dpi) * scale
        val r = sheetW - mmToPx(c.marginR, dpi) * scale
        val b = sheetH - mmToPx(c.marginB, dpi) * scale
        if (r - l < 4 || b - t < 4) return listOf(Cell(0f, 0f, sheetW.toFloat(), sheetH.toFloat()))
        val g = grid(if (c.paper.roll) 1 else c.nUp, sheetW > sheetH)
        val gap = if (g[0] * g[1] > 1) mmToPx(3f, dpi) else 0f
        val cw = (r - l - gap * (g[0] - 1)) / g[0]
        val ch = (b - t - gap * (g[1] - 1)) / g[1]
        val out = ArrayList<Cell>()
        for (row in 0 until g[1]) for (col in 0 until g[0]) {
            val x = l + col * (cw + gap); val y = t + row * (ch + gap)
            out.add(Cell(x, y, x + cw, y + ch))
        }
        return out
    }

    /** srcW/srcH are the source page size in points (1/72 in). */
    fun place(cell: Cell, srcW: Float, srcH: Float, c: LayoutConfig, dpi: Int): Placement {
        val rotated = c.autoRotate && !c.paper.roll && c.scaleMode != ScaleMode.ACTUAL &&
            (srcW > srcH * 1.02f) != (cell.w > cell.h * 1.02f) && Math.abs(srcW - srcH) > 0.02f * srcH
        val sw = if (rotated) srcH else srcW
        val sh = if (rotated) srcW else srcH
        val fit = Math.min(cell.w / sw, cell.h / sh)
        val s = when (c.scaleMode) {
            ScaleMode.FIT -> fit
            ScaleMode.FILL -> Math.max(cell.w / sw, cell.h / sh)
            ScaleMode.ACTUAL -> dpi / 72f
            ScaleMode.CUSTOM -> fit * Math.max(5, c.scalePct) / 100f
        }
        val w = sw * s; val h = sh * s
        return Placement(cell.l + (cell.w - w) / 2 + c.offsetX * cell.w, cell.t + (cell.h - h) / 2 + c.offsetY * cell.h, w, h, rotated, cell)
    }

    /** "1-3,5,8-" -> zero-based page indices, in the order written. Blank means all pages. */
    fun parseRange(text: String, total: Int): List<Int> {
        if (text.isBlank()) return (0 until total).toList()
        val out = ArrayList<Int>()
        for (part in text.split(',', ';', ' ')) {
            val p = part.trim(); if (p.isEmpty()) continue
            val i = p.indexOf('-')
            if (i < 0) { p.toIntOrNull()?.let { if (it in 1..total) out.add(it - 1) }; continue }
            val a = p.substring(0, i).trim().toIntOrNull() ?: 1
            val b = p.substring(i + 1).trim().toIntOrNull() ?: total
            if (a <= b) for (n in Math.max(1, a)..Math.min(total, b)) out.add(n - 1)
            else for (n in Math.min(total, a) downTo Math.max(1, b)) out.add(n - 1)
        }
        return out
    }

    fun sheetCount(pages: Int, c: LayoutConfig): Int {
        val n = if (c.paper.roll) 1 else Math.max(1, c.nUp)
        return (pages + n - 1) / n
    }

    /** Never let the user set margins below what the printer hardware can print (left, top, right, bottom in mm). */
    fun clampMargins(c: LayoutConfig, min: FloatArray) {
        c.marginL = Math.max(c.marginL, min[0]); c.marginT = Math.max(c.marginT, min[1])
        c.marginR = Math.max(c.marginR, min[2]); c.marginB = Math.max(c.marginB, min[3])
    }
}
