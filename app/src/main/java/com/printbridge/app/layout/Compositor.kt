package com.printbridge.app.layout

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import com.printbridge.app.core.LayoutConfig
import com.printbridge.app.doc.PageSource
import com.printbridge.app.encode.RasterPage

/** Bitmap-backed sheet handed to the encoders. */
class BitmapPage(val bitmap: Bitmap) : RasterPage {
    override val width: Int get() = bitmap.width
    override val height: Int get() = bitmap.height
    override fun row(y: Int, out: IntArray) { bitmap.getPixels(out, 0, bitmap.width, 0, y, bitmap.width, 1) }
}

/** Draws source pages onto a sheet according to the layout. The same code feeds the preview and the printer. */
object Compositor {
    /**
     * @param pages source page indices for this sheet (one per n-up cell)
     * @param forPrinter true = output in portrait feed orientation (landscape sheets are turned 90 degrees)
     */
    fun sheet(src: PageSource, pages: List<Int>, c: LayoutConfig, dpi: Int, rollDots: Int, forPrinter: Boolean): Bitmap {
        val first = src.sizePt(pages.first())
        val size = LayoutMath.sheetPx(c, dpi, first[1] / first[0], rollDots)
        val w = size[0]; val h = size[1]
        val turn = forPrinter && w > h && !c.paper.roll
        val bmp = Bitmap.createBitmap(if (turn) h else w, if (turn) w else h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val canvas = Canvas(bmp)
        if (turn) { canvas.translate(h.toFloat(), 0f); canvas.rotate(90f) }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        if (!c.color) paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        val cells = LayoutMath.cells(c, w, h, dpi)
        pages.forEachIndexed { k, p ->
            if (k >= cells.size) return@forEachIndexed
            val cell = cells[k]
            val pt = src.sizePt(p)
            val pl = LayoutMath.place(cell, pt[0], pt[1], c, dpi)
            // Never render a tile bigger than about twice the sheet, however far the user zooms in.
            val cap = Math.min(1f, 2f * Math.max(w, h) / Math.max(pl.w, pl.h))
            val rw = Math.max(1, Math.round((if (pl.rotated) pl.h else pl.w) * cap))
            val rh = Math.max(1, Math.round((if (pl.rotated) pl.w else pl.h) * cap))
            val tile = src.render(p, rw, rh)
            canvas.save()
            canvas.clipRect(cell.l, cell.t, cell.r, cell.b)
            if (pl.rotated) {
                canvas.translate(pl.l + pl.w, pl.t); canvas.rotate(90f)
                canvas.drawBitmap(tile, null, RectF(0f, 0f, pl.h, pl.w), paint)
            } else {
                canvas.drawBitmap(tile, null, RectF(pl.l, pl.t, pl.l + pl.w, pl.t + pl.h), paint)
            }
            canvas.restore()
            tile.recycle()
        }
        return if (c.paper.roll && forPrinter) trimBottom(bmp, Math.round(LayoutMath.mmToPx(c.marginB, dpi))) else bmp
    }

    /** Receipt paper: cut the sheet just below the last printed row instead of feeding blank paper. */
    private fun trimBottom(b: Bitmap, keep: Int): Bitmap {
        val row = IntArray(b.width)
        var y = b.height - 1
        scan@ while (y > 0) {
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            for (p in row) if ((p and 0xFFFFFF) != 0xFFFFFF) break@scan
            y--
        }
        val h = Math.min(b.height, y + 1 + Math.max(8, keep))
        if (h >= b.height) return b
        val out = Bitmap.createBitmap(b, 0, 0, b.width, h)
        b.recycle()
        return out
    }
}
