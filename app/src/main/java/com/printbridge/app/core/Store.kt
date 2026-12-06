package com.printbridge.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local source of truth for profiles, history and settings. One JSON file on disk.
 * The same JSON document is what gets synced to the Google account (see cloud/SyncManager),
 * merged per item by `updatedAt` so two devices can both make changes.
 */
class Store(private val dir: File) {
    private val file = File(dir, "state.json")
    private val profiles = LinkedHashMap<String, PrinterProfile>()
    private val history = LinkedHashMap<String, HistoryItem>()
    private var settings = JSONObject()
    private var settingsUpdatedAt = 0L

    /** Called after every local change; the app hooks sync onto it. */
    var onChanged: (() -> Unit)? = null

    init { load() }

    @Synchronized
    private fun load() {
        if (!file.exists()) return
        runCatching { apply(JSONObject(file.readText()), replace = true) }
    }

    @Synchronized
    private fun save() {
        dir.mkdirs()
        val tmp = File(dir, "state.json.tmp")
        tmp.writeText(export().toString())
        tmp.renameTo(file)
    }

    @Synchronized
    fun export(): JSONObject {
        val p = JSONArray(); profiles.values.forEach { p.put(it.toJson()) }
        val h = JSONArray(); history.values.forEach { h.put(it.toJson()) }
        return JSONObject().put("schema", 1).put("profiles", p).put("history", h)
            .put("settings", settings).put("settingsUpdatedAt", settingsUpdatedAt)
    }

    /** Merge a remote state document. Returns true when local data changed. */
    @Synchronized
    fun merge(remote: JSONObject): Boolean {
        val changed = apply(remote, replace = false)
        if (changed) save()
        return changed
    }

    private fun apply(o: JSONObject, replace: Boolean): Boolean {
        var changed = false
        val p = o.optJSONArray("profiles") ?: JSONArray()
        for (i in 0 until p.length()) {
            val item = PrinterProfile.fromJson(p.getJSONObject(i))
            val mine = profiles[item.id]
            if (replace || mine == null || item.updatedAt > mine.updatedAt) { profiles[item.id] = item; changed = true }
        }
        val h = o.optJSONArray("history") ?: JSONArray()
        for (i in 0 until h.length()) {
            val item = HistoryItem.fromJson(h.getJSONObject(i))
            val mine = history[item.id]
            if (replace || mine == null || item.updatedAt > mine.updatedAt) { history[item.id] = item; changed = true }
        }
        val ts = o.optLong("settingsUpdatedAt")
        if (replace || ts > settingsUpdatedAt) {
            settings = o.optJSONObject("settings") ?: JSONObject()
            settingsUpdatedAt = ts
            changed = true
        }
        trimHistory()
        return changed
    }

    private fun trimHistory() {
        if (history.size <= MAX_HISTORY) return
        val drop = history.values.sortedBy { it.time }.take(history.size - MAX_HISTORY)
        drop.forEach { history.remove(it.id) }
    }

    @Synchronized fun profiles(): List<PrinterProfile> = profiles.values.filter { !it.deleted }.sortedBy { it.name.lowercase() }
    @Synchronized fun profile(id: String?): PrinterProfile? = profiles[id]?.takeIf { !it.deleted }

    fun putProfile(p: PrinterProfile) {
        synchronized(this) { p.updatedAt = System.currentTimeMillis(); profiles[p.id] = p; save() }
        onChanged?.invoke()
    }

    fun deleteProfile(id: String) {
        synchronized(this) {
            val p = profiles[id] ?: return
            p.deleted = true; p.updatedAt = System.currentTimeMillis()
            if (setting("defaultPrinter") == id) putSettingLocked("defaultPrinter", "")
            save()
        }
        onChanged?.invoke()
    }

    @Synchronized fun history(): List<HistoryItem> = history.values.filter { !it.deleted }.sortedByDescending { it.time }

    fun addHistory(h: HistoryItem) {
        synchronized(this) { h.updatedAt = System.currentTimeMillis(); history[h.id] = h; trimHistory(); save() }
        onChanged?.invoke()
    }

    fun deleteHistory(id: String) {
        synchronized(this) {
            val h = history[id] ?: return
            h.deleted = true; h.updatedAt = System.currentTimeMillis(); save()
        }
        onChanged?.invoke()
    }

    @Synchronized fun setting(key: String, def: String = ""): String = settings.optString(key, def)

    fun putSetting(key: String, value: String) {
        synchronized(this) { putSettingLocked(key, value); save() }
        onChanged?.invoke()
    }

    private fun putSettingLocked(key: String, value: String) {
        settings.put(key, value); settingsUpdatedAt = System.currentTimeMillis()
    }

    fun defaultPrinter(): PrinterProfile? = profile(setting("defaultPrinter")) ?: profiles().firstOrNull()

    companion object { const val MAX_HISTORY = 200 }
}
