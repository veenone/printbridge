package com.printbridge.app.doc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import java.io.File

/** Anything that can hand out pages as bitmaps: a PDF, or a set of pictures. */
interface PageSource {
    val pageCount: Int
    /** Natural page size in points (1/72 inch). */
    fun sizePt(i: Int): FloatArray
    /** Render page `i` to exactly w x h pixels on a white background. */
    fun render(i: Int, w: Int, h: Int): Bitmap
    fun close()
}

class PdfSource(file: File) : PageSource {
    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(pfd)
    private val sizes = HashMap<Int, FloatArray>()

    override val pageCount: Int get() = renderer.pageCount

    @Synchronized
    override fun sizePt(i: Int): FloatArray = sizes.getOrPut(i) {
        renderer.openPage(i).use { floatArrayOf(it.width.toFloat(), it.height.toFloat()) }
    }

    @Synchronized
    override fun render(i: Int, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        renderer.openPage(i).use { it.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT) }
        return bmp
    }

    @Synchronized
    override fun close() { runCatching { renderer.close() }; runCatching { pfd.close() } }
}

class ImageSource(private val files: List<File>) : PageSource {
    private val meta = HashMap<Int, IntArray>()   // width, height (after rotation), exif degrees

    override val pageCount: Int get() = files.size

    private fun info(i: Int): IntArray = synchronized(meta) {
        meta.getOrPut(i) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(files[i].path, o)
            val deg = runCatching {
                when (ExifInterface(files[i].path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            }.getOrDefault(0)
            val w = Math.max(1, o.outWidth); val h = Math.max(1, o.outHeight)
            if (deg == 90 || deg == 270) intArrayOf(h, w, deg) else intArrayOf(w, h, deg)
        }
    }

    /** Pictures have no physical size; treat them as 150 ppi so "actual size" gives a sensible print. */
    override fun sizePt(i: Int): FloatArray { val m = info(i); return floatArrayOf(m[0] * 72f / 150f, m[1] * 72f / 150f) }

    override fun render(i: Int, w: Int, h: Int): Bitmap {
        val m = info(i)
        val o = BitmapFactory.Options()
        var sample = 1
        while (m[0] / (sample * 2) >= w && m[1] / (sample * 2) >= h) sample *= 2
        o.inSampleSize = sample
        val raw = BitmapFactory.decodeFile(files[i].path, o) ?: throw java.io.IOException("Cannot decode image ${files[i].name}")
        val out = Bitmap.createBitmap(Math.max(1, w), Math.max(1, h), Bitmap.Config.ARGB_8888)
        out.eraseColor(Color.WHITE)
        val c = Canvas(out)
        val mx = Matrix()
        mx.postTranslate(-raw.width / 2f, -raw.height / 2f)
        mx.postRotate(m[2].toFloat())
        val rw = if (m[2] == 90 || m[2] == 270) raw.height else raw.width
        val rh = if (m[2] == 90 || m[2] == 270) raw.width else raw.height
        mx.postScale(w.toFloat() / rw, h.toFloat() / rh)
        mx.postTranslate(w / 2f, h / 2f)
        c.drawBitmap(raw, mx, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        raw.recycle()
        return out
    }

    override fun close() {}
}
