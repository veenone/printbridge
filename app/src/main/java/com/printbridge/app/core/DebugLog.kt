package com.printbridge.app.core

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Plain-text trail of the print and document steps, kept in the app's files dir so it can be copied from Account. */
object DebugLog {
    private const val NAME = "debug.log"
    private const val MAX_BYTES = 60_000
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun log(ctx: Context, msg: String) {
        Log.d("PrintBridge", msg)
        val f = File(ctx.applicationContext.filesDir, NAME)
        // Keep the newest half once the file grows past the cap, so a long session never fills storage.
        if (f.exists() && f.length() > MAX_BYTES) {
            val keep = f.readText().takeLast(MAX_BYTES / 2)
            f.writeText(keep)
        }
        f.appendText("${stamp.format(Date())} $msg\n")
    }

    fun read(ctx: Context): String = File(ctx.applicationContext.filesDir, NAME).takeIf { it.exists() }?.readText().orEmpty()

    @Synchronized
    fun clear(ctx: Context) { File(ctx.applicationContext.filesDir, NAME).delete() }
}
