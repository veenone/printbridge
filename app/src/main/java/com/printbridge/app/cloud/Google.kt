package com.printbridge.app.cloud

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.printbridge.app.App
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Google account link using the account already on the device (AccountManager), so the app needs no
 * Google SDK. The OAuth client must exist in a Google Cloud project: an "Android" client with this
 * app's package name and signing SHA-1, and the Drive API enabled. See README, "Google account setup".
 */
class GoogleAuth(ctx: Context) {
    private val app = ctx.applicationContext
    private val prefs = app.getSharedPreferences("account", Context.MODE_PRIVATE)
    private val am = AccountManager.get(app)

    var accountName: String?
        get() = prefs.getString("name", null)
        private set(v) { prefs.edit().putString("name", v).apply() }

    val signedIn: Boolean get() = accountName != null

    fun chooseIntent(): Intent =
        AccountManager.newChooseAccountIntent(null, null, arrayOf(TYPE), "Choose the Google account that stores your printers and history", null, null, null)

    /** Call from onActivityResult of the chooser. Shows Google's consent screen the first time. */
    fun authorize(activity: Activity, name: String, cb: (String?) -> Unit) {
        am.getAuthToken(Account(name, TYPE), SCOPE, null, activity, { f ->
            try {
                if (f.result.getString(AccountManager.KEY_AUTHTOKEN) != null) { accountName = name; cb(null) }
                else cb("Google did not return an access token")
            } catch (e: Exception) { cb(e.message ?: "Sign-in was cancelled") }
        }, Handler(Looper.getMainLooper()))
    }

    /** Background token fetch. Never call on the main thread. */
    fun token(): String {
        val name = accountName ?: throw IOException("Not signed in")
        val b = am.getAuthToken(Account(name, TYPE), SCOPE, null, false, null, null).getResult(30, TimeUnit.SECONDS)
        return b.getString(AccountManager.KEY_AUTHTOKEN) ?: throw IOException("Google sign-in needs attention. Open Account and sign in again.")
    }

    fun invalidate(token: String) = am.invalidateAuthToken(TYPE, token)

    fun signOut() { runCatching { invalidate(token()) }; accountName = null }

    companion object {
        const val TYPE = "com.google"
        /** appdata = private app folder for sync; drive.readonly = browse and download the user's files to print. */
        const val SCOPE = "oauth2:https://www.googleapis.com/auth/drive.appdata https://www.googleapis.com/auth/drive.readonly"
    }
}

data class DriveFile(val id: String, val name: String, val mime: String, val size: Long) {
    val folder: Boolean get() = mime == "application/vnd.google-apps.folder"
    val native: Boolean get() = mime.startsWith("application/vnd.google-apps.") && !folder
}

/** The handful of Drive REST v3 calls the app needs, over HttpURLConnection. All calls block. */
class DriveApi(private val auth: GoogleAuth) {
    private class Unauthorized : IOException("unauthorized")

    private fun <T> call(block: (String) -> T): T {
        val t = auth.token()
        return try { block(t) } catch (e: Unauthorized) { auth.invalidate(t); block(auth.token()) }
    }

    private fun open(url: String, token: String, method: String = "GET"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 60000
        c.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 401) throw Unauthorized()
        if (code !in 200..299) {
            val body = runCatching { c.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull() ?: ""
            val msg = runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(body.take(200))
            throw IOException("Google Drive: $msg (HTTP $code)")
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun list(folderId: String, search: String): List<DriveFile> = call { t ->
        val q = if (search.isNotBlank()) "name contains '${search.replace("\\", "\\\\").replace("'", "\\'")}' and trashed=false"
                else "'$folderId' in parents and trashed=false"
        val c = open("$API/files?pageSize=200&orderBy=folder,name&fields=" + enc("files(id,name,mimeType,size)") + "&q=" + enc(q), t)
        try {
            check(c)
            val a = JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).optJSONArray("files")
            (0 until (a?.length() ?: 0)).map { i ->
                val o = a!!.getJSONObject(i)
                DriveFile(o.getString("id"), o.optString("name"), o.optString("mimeType"), o.optLong("size"))
            }
        } finally { c.disconnect() }
    }

    /** Google Docs/Sheets/Slides are exported as PDF; everything else is downloaded as-is. */
    fun download(f: DriveFile, dir: File): File = call { t ->
        val url = if (f.native) "$API/files/${f.id}/export?mimeType=" + enc("application/pdf") else "$API/files/${f.id}?alt=media"
        val name = f.name.replace(Regex("[^\\w.\\- ]"), "_").take(80).ifBlank { "file" }
        val out = File(dir.apply { mkdirs() }, if (f.native) "$name.pdf" else name)
        val c = open(url, t)
        try { check(c); c.inputStream.use { i -> out.outputStream().use { i.copyTo(it) } }; out } finally { c.disconnect() }
    }

    /** The synced state document in the hidden per-app Drive folder: file id (or null) and content (or null). */
    fun readState(): Pair<String?, JSONObject?> = call { t ->
        val c = open("$API/files?spaces=appDataFolder&fields=" + enc("files(id,name)") + "&q=" + enc("name='$STATE'"), t)
        val id = try {
            check(c)
            JSONObject(c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }).optJSONArray("files")?.optJSONObject(0)?.optString("id")
        } finally { c.disconnect() }
        if (id.isNullOrEmpty()) return@call Pair<String?, JSONObject?>(null, null)
        val d = open("$API/files/$id?alt=media", t)
        try { check(d); Pair<String?, JSONObject?>(id, JSONObject(d.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })) } finally { d.disconnect() }
    }

    fun writeState(id: String?, state: JSONObject) {
        call { t ->
            val body = state.toString().toByteArray(Charsets.UTF_8)
            val c: HttpURLConnection
            val payload: ByteArray
            if (id == null) {
                val b = "printbridge${System.nanoTime()}"
                val meta = JSONObject().put("name", STATE).put("parents", org.json.JSONArray().put("appDataFolder")).toString()
                payload = ("--$b\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$b\r\nContent-Type: application/json\r\n\r\n").toByteArray() +
                    body + "\r\n--$b--\r\n".toByteArray()
                c = open("$UPLOAD/files?uploadType=multipart", t, "POST")
                c.setRequestProperty("Content-Type", "multipart/related; boundary=$b")
            } else {
                payload = body
                c = open("$UPLOAD/files/$id?uploadType=media", t, "PATCH")
                c.setRequestProperty("Content-Type", "application/json")
            }
            try {
                c.doOutput = true
                c.setFixedLengthStreamingMode(payload.size)
                c.outputStream.use { it.write(payload) }
                check(c)
            } finally { c.disconnect() }
        }
    }

    companion object {
        const val API = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val STATE = "printbridge-state.json"
    }
}

/** Two-way sync of profiles, history and settings with the signed-in Google account. */
class SyncManager(private val app: App) {
    private val prefs = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    @Volatile private var running = false
    private val kick = Runnable { app.io.execute { syncNow() } }

    val lastSync: Long get() = prefs.getLong("last", 0)
    val lastError: String get() = prefs.getString("error", "") ?: ""

    /** Debounced: many quick edits become one upload. */
    fun schedule() {
        if (!app.auth.signedIn) return
        app.main.removeCallbacks(kick)
        app.main.postDelayed(kick, 4000)
    }

    /** Download, merge item by item (newest edit wins), upload. Returns an error message or null. */
    fun syncNow(): String? {
        if (!app.auth.signedIn) return "Not signed in"
        if (running) return null
        running = true
        return try {
            val (id, remote) = app.drive.readState()
            if (remote != null) app.store.merge(remote)
            app.drive.writeState(id, app.store.export())
            prefs.edit().putLong("last", System.currentTimeMillis()).putString("error", "").apply()
            null
        } catch (e: Exception) {
            val msg = e.message ?: e.toString()
            prefs.edit().putString("error", msg).apply()
            msg
        } finally { running = false }
    }
}
