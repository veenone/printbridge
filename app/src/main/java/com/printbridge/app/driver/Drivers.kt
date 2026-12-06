package com.printbridge.app.driver

import com.printbridge.app.core.Language
import com.printbridge.app.core.Paper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Printer identity as reported by the device itself:
 *  - USB: IEEE 1284 Device ID string (GET_DEVICE_ID class request)
 *  - IPP: `printer-device-id` attribute
 *  - RAW 9100: `@PJL INFO ID`
 *  - mDNS TXT: usb_MFG / usb_MDL / pdl
 */
data class DeviceIdentity(val mfg: String, val mdl: String, val cmd: List<String>, val raw: String) {
    val display: String get() = listOf(mfg, mdl).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Unknown printer" }

    companion object {
        /** Parse "MFG:HP;MDL:LaserJet 1020;CMD:PCL,PJL;CLS:PRINTER;" */
        fun parse1284(raw: String): DeviceIdentity {
            val map = HashMap<String, String>()
            raw.split(';').forEach { part ->
                val i = part.indexOf(':')
                if (i > 0) map[part.substring(0, i).trim().uppercase()] = part.substring(i + 1).trim()
            }
            val mfg = map["MFG"] ?: map["MANUFACTURER"] ?: ""
            val mdl = map["MDL"] ?: map["MODEL"] ?: ""
            val cmd = (map["CMD"] ?: map["COMMAND SET"] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return DeviceIdentity(mfg, mdl, cmd, raw)
        }

        /** Build from a free-form product string such as the PJL INFO ID answer. */
        fun fromProduct(product: String, cmd: List<String> = emptyList()): DeviceIdentity {
            val p = product.trim().trim('"')
            val sp = p.indexOf(' ')
            val mfg = if (sp > 0) p.substring(0, sp) else p
            val mdl = if (sp > 0) p.substring(sp + 1) else ""
            return DeviceIdentity(mfg, mdl, cmd, "MFG:$mfg;MDL:$mdl;CMD:${cmd.joinToString(",")};")
        }
    }
}

/**
 * A driver pack. It is data, not code: it tells the app which built-in encoder to use for a printer
 * and with which parameters. Android cannot load vendor PC drivers, so "installing a driver" here
 * means downloading the pack that matches the detected device identifier.
 */
data class DriverPack(
    val id: String,
    val name: String,
    val version: Int,
    val language: Language,
    val color: Boolean,
    val dpis: List<Int>,
    val defaultDpi: Int,
    val papers: List<Paper>,
    /** Hardware unprintable margins in mm: left, top, right, bottom. The layout editor clamps to these. */
    val minMarginMm: FloatArray,
    val duplex: Boolean,
    val pjl: Boolean,
    /** Printable width in dots for roll/thermal printers, 0 otherwise. */
    val rollDots: Int,
    val cut: Boolean,
    val initHex: String,
    val finishHex: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("version", version).put("language", language.name)
        .put("color", color).put("dpis", JSONArray(dpis)).put("defaultDpi", defaultDpi)
        .put("papers", JSONArray(papers.map { it.name }))
        .put("minMarginMm", JSONArray(minMarginMm.map { it.toDouble() }))
        .put("duplex", duplex).put("pjl", pjl).put("rollDots", rollDots).put("cut", cut)
        .put("initHex", initHex).put("finishHex", finishHex)

    companion object {
        fun fromJson(o: JSONObject): DriverPack {
            val lang = Language.of(o.optString("language"))
                ?: throw IllegalArgumentException("Driver '${o.optString("id")}' needs language '${o.optString("language")}', which this app version cannot encode")
            val d = o.optJSONArray("dpis") ?: JSONArray()
            val p = o.optJSONArray("papers") ?: JSONArray()
            val m = o.optJSONArray("minMarginMm") ?: JSONArray()
            val papers = (0 until p.length()).map { Paper.of(p.optString(it)) }.ifEmpty { listOf(Paper.A4, Paper.LETTER) }
            return DriverPack(
                id = o.getString("id"), name = o.optString("name", o.getString("id")), version = o.optInt("version", 1),
                language = lang, color = o.optBoolean("color"),
                dpis = (0 until d.length()).map { d.optInt(it) }.ifEmpty { listOf(300) },
                defaultDpi = o.optInt("defaultDpi", 300), papers = papers,
                minMarginMm = FloatArray(4) { if (it < m.length()) m.optDouble(it, 0.0).toFloat() else 0f },
                duplex = o.optBoolean("duplex"), pjl = o.optBoolean("pjl"),
                rollDots = o.optInt("rollDots"), cut = o.optBoolean("cut"),
                initHex = o.optString("initHex"), finishHex = o.optString("finishHex")
            )
        }
    }
}

/** One line of a catalog index: which identities a pack is for and where to get it. */
data class CatalogEntry(
    val id: String, val name: String, val version: Int, val url: String, val sha256: String,
    val mfg: String, val mdl: String, val cmd: String, val priority: Int
) {
    /** 0 = no match. Every rule the entry states must hold; model matches outrank maker and command-set matches. */
    fun score(d: DeviceIdentity): Int {
        fun rx(p: String, s: String) = runCatching { Regex(p, RegexOption.IGNORE_CASE).containsMatchIn(s) }.getOrDefault(false)
        var s = 0
        if (mfg.isNotEmpty()) { if (!rx(mfg, d.mfg)) return 0; s += 300 }
        if (mdl.isNotEmpty()) { if (!rx(mdl, d.mdl)) return 0; s += 1000 }
        if (cmd.isNotEmpty()) { if (d.cmd.none { rx(cmd, it) }) return 0; s += 100 }
        return if (s == 0) 0 else s + priority
    }

    companion object {
        fun list(index: JSONObject): List<CatalogEntry> {
            val a = index.optJSONArray("drivers") ?: return emptyList()
            return (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val m = o.optJSONObject("match") ?: JSONObject()
                CatalogEntry(
                    o.getString("id"), o.optString("name"), o.optInt("version", 1), o.optString("url"),
                    o.optString("sha256"), m.optString("mfg"), m.optString("mdl"), m.optString("cmd"), o.optInt("priority")
                )
            }
        }
    }
}

class ResolveResult(val pack: DriverPack?, val origin: String, val log: List<String>)

/**
 * Finds, downloads, verifies and caches driver packs.
 * Order: remote catalog (if configured and reachable) -> packs already installed -> built-in generics.
 */
class DriverRepository(
    private val dir: File,
    /** Opens a bundled asset such as "drivers/index.json". */
    private val asset: (String) -> InputStream,
    /** Fetches a URL and returns the body. Injected so it can be bound to a network and tested. */
    private val fetch: (String) -> ByteArray
) {
    init { dir.mkdirs() }

    fun installed(): List<DriverPack> =
        (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull { f ->
            runCatching { DriverPack.fromJson(JSONObject(f.readText())) }.getOrNull()
        }

    fun builtinEntries(): List<CatalogEntry> =
        CatalogEntry.list(JSONObject(asset("drivers/index.json").use { it.readBytes().toString(Charsets.UTF_8) }))

    private fun builtin(id: String): DriverPack? = runCatching {
        DriverPack.fromJson(JSONObject(asset("drivers/$id.json").use { it.readBytes().toString(Charsets.UTF_8) }))
    }.getOrNull()

    /** Installed packs win over built-ins with the same id (they may be newer). */
    fun get(id: String): DriverPack? {
        val f = File(dir, "$id.json")
        if (f.exists()) runCatching { return DriverPack.fromJson(JSONObject(f.readText())) }
        return builtin(id)
    }

    fun all(): List<DriverPack> {
        val map = LinkedHashMap<String, DriverPack>()
        builtinEntries().forEach { e -> builtin(e.id)?.let { map[it.id] = it } }
        installed().forEach { map[it.id] = it }
        return map.values.toList()
    }

    /** Detect -> match -> download -> verify -> install. Never throws; the log explains what happened. */
    fun resolve(identity: DeviceIdentity, catalogUrl: String): ResolveResult {
        val log = ArrayList<String>()
        log += "Device ID: ${identity.raw.ifBlank { identity.display }}"
        if (catalogUrl.isNotBlank()) {
            try {
                val entries = CatalogEntry.list(JSONObject(String(fetch(catalogUrl), Charsets.UTF_8)))
                val best = entries.map { it to it.score(identity) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
                if (best != null) {
                    val have = get(best.id)
                    if (have != null && have.version >= best.version && File(dir, "${best.id}.json").exists()) {
                        log += "Driver '${have.name}' v${have.version} already installed"
                        return ResolveResult(have, "installed", log)
                    }
                    val url = if (best.url.startsWith("http")) best.url else catalogUrl.substringBeforeLast('/') + "/" + best.url
                    val bytes = fetch(url)
                    val sum = sha256(bytes)
                    if (best.sha256.isBlank() || !best.sha256.equals(sum, true))
                        throw SecurityException("checksum mismatch for ${best.id} (catalog ${best.sha256.take(12)}, file ${sum.take(12)})")
                    val pack = DriverPack.fromJson(JSONObject(String(bytes, Charsets.UTF_8)))
                    File(dir, "${pack.id}.json").writeBytes(bytes)
                    log += "Downloaded and verified driver '${pack.name}' v${pack.version}"
                    return ResolveResult(pack, "downloaded", log)
                }
                log += "Catalog has no driver for this device"
            } catch (e: Exception) {
                log += "Catalog unavailable: ${e.message}"
            }
        } else {
            log += "No driver catalog URL configured (Account > Driver catalog)"
        }
        val local = installed().firstOrNull { it.name.contains(identity.mdl, true) && identity.mdl.isNotBlank() }
        if (local != null) { log += "Using installed driver '${local.name}'"; return ResolveResult(local, "installed", log) }
        val generic = builtinEntries().map { it to it.score(identity) }.filter { it.second > 0 }.maxByOrNull { it.second }?.first
        val pack = generic?.let { builtin(it.id) }
        if (pack != null) { log += "Using built-in driver '${pack.name}'"; return ResolveResult(pack, "built-in", log) }
        log += "No compatible driver. The printer's command set (${identity.cmd.joinToString(",").ifBlank { "unknown" }}) is not supported yet"
        return ResolveResult(null, "none", log)
    }

    companion object {
        fun sha256(b: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        fun hex(s: String): ByteArray {
            val c = s.filter { !it.isWhitespace() }
            return ByteArray(c.length / 2) { c.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
