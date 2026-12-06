package com.printbridge.app

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.printbridge.app.cloud.DriveApi
import com.printbridge.app.cloud.GoogleAuth
import com.printbridge.app.cloud.SyncManager
import com.printbridge.app.core.Store
import com.printbridge.app.doc.DocSession
import com.printbridge.app.driver.DriverRepository
import com.printbridge.app.net.NetBinder
import com.printbridge.app.print.PrintEngine
import com.printbridge.app.usb.UsbPort
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Process-wide singletons. Deliberately plain: no DI framework, no third-party libraries. */
class App : Application() {
    lateinit var store: Store
    lateinit var binder: NetBinder
    lateinit var drivers: DriverRepository
    lateinit var usb: UsbPort
    lateinit var auth: GoogleAuth
    lateinit var drive: DriveApi
    lateinit var sync: SyncManager
    lateinit var engine: PrintEngine

    val io: ExecutorService = Executors.newCachedThreadPool()
    val main = Handler(Looper.getMainLooper())
    val sessions = ConcurrentHashMap<String, DocSession>()

    override fun onCreate() {
        super.onCreate()
        // Needed so the fallback HTML->PDF path can draw pages that are not on screen.
        runCatching { WebView.enableSlowWholeDocumentDraw() }
        store = Store(filesDir)
        binder = NetBinder(this)
        drivers = DriverRepository(File(filesDir, "drivers"), { assets.open(it) }, { binder.fetch(it) })
        usb = UsbPort(this)
        auth = GoogleAuth(this)
        drive = DriveApi(auth)
        sync = SyncManager(this)
        engine = PrintEngine(this)
        store.onChanged = { sync.schedule() }
        val stale = System.currentTimeMillis() - 12 * 3600 * 1000L
        for (d in listOf("work", "spool", "capture")) File(cacheDir, d).listFiles()?.filter { it.lastModified() < stale }?.forEach { it.deleteRecursively() }
        if (auth.signedIn) sync.schedule()
    }

    /** Where the driver catalog lives. Set it in Account > Driver catalog; see driver-catalog/README.md. */
    fun catalogUrl(): String = store.setting("catalogUrl", Config.DEFAULT_CATALOG_URL)
}

object Config {
    /** Leave blank to use only bundled drivers until a catalog URL is entered in the app. */
    const val DEFAULT_CATALOG_URL = ""
    const val VERSION = "1.0.0"
}
