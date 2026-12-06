package android.print

import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * Runs a PrintDocumentAdapter (the one WebView hands out) straight into a PDF file, without showing
 * the system print dialog. The result callbacks have package-private constructors, which is why this
 * helper lives in the android.print package. If a future Android release closes that door the call
 * fails with an error and doc/HtmlRenderer falls back to drawing the WebView page by page.
 */
object PdfBridge {
    fun write(adapter: PrintDocumentAdapter, attrs: PrintAttributes, out: File, done: (Boolean, String?) -> Unit) {
        try {
            adapter.onLayout(null, attrs, CancellationSignal(), object : PrintDocumentAdapter.LayoutResultCallback() {
                override fun onLayoutFinished(info: PrintDocumentInfo?, changed: Boolean) {
                    try {
                        val pfd = ParcelFileDescriptor.open(out,
                            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_READ_WRITE)
                        adapter.onWrite(arrayOf(PageRange.ALL_PAGES), pfd, CancellationSignal(), object : PrintDocumentAdapter.WriteResultCallback() {
                            override fun onWriteFinished(pages: Array<PageRange>?) {
                                runCatching { pfd.close() }
                                done(out.length() > 0, if (out.length() > 0) null else "empty PDF")
                            }
                            override fun onWriteFailed(error: CharSequence?) { runCatching { pfd.close() }; done(false, error?.toString() ?: "write failed") }
                            override fun onWriteCancelled() { runCatching { pfd.close() }; done(false, "cancelled") }
                        })
                    } catch (t: Throwable) { done(false, t.toString()) }
                }
                override fun onLayoutFailed(error: CharSequence?) { done(false, error?.toString() ?: "layout failed") }
                override fun onLayoutCancelled() { done(false, "cancelled") }
            }, null)
        } catch (t: Throwable) { done(false, t.toString()) }
    }
}
