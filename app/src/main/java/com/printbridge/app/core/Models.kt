package com.printbridge.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** How the phone reaches the printer. WIFI and ETHERNET are both IP links; the app binds sockets to the chosen one. */
enum class Connection { WIFI, ETHERNET, USB }

/** Wire protocol used to deliver the job. */
enum class Protocol { IPP, IPPS, RAW, LPR, USB }

/** Page description language the printer understands. */
enum class Language(val mime: String) {
    PDF("application/pdf"),
    PWG("image/pwg-raster"),
    URF("image/urf"),
    PCL5("application/vnd.hp-PCL"),
    PCL5C("application/vnd.hp-PCL"),
    POSTSCRIPT("application/postscript"),
    ESCPOS("application/octet-stream"),
    ESCP2("application/octet-stream"),
    JPEG("image/jpeg");

    companion object {
        fun of(s: String?): Language? = values().firstOrNull { it.name.equals(s, true) }
    }
}

enum class Paper(val label: String, val wMm: Float, val hMm: Float, val ippName: String, val pclCode: Int, val roll: Boolean = false) {
    A4("A4", 210f, 297f, "iso_a4_210x297mm", 26),
    LETTER("Letter", 215.9f, 279.4f, "na_letter_8.5x11in", 2),
    LEGAL("Legal", 215.9f, 355.6f, "na_legal_8.5x14in", 3),
    A3("A3", 297f, 420f, "iso_a3_297x420mm", 27),
    A5("A5", 148f, 210f, "iso_a5_148x210mm", 25),
    A6("A6", 105f, 148f, "iso_a6_105x148mm", 24),
    PHOTO_4X6("Photo 4x6 in", 101.6f, 152.4f, "na_index-4x6_4x6in", 0),
    PHOTO_5X7("Photo 5x7 in", 127f, 177.8f, "na_5x7_5x7in", 0),
    ROLL58("Roll 58 mm", 48f, 0f, "roll_58mm", 0, true),
    ROLL80("Roll 80 mm", 72f, 0f, "roll_80mm", 0, true),
    CUSTOM("Custom", 0f, 0f, "custom", 0);

    companion object {
        fun of(s: String?): Paper = values().firstOrNull { it.name.equals(s, true) } ?: A4
    }
}

enum class ScaleMode { FIT, FILL, ACTUAL, CUSTOM }
enum class Duplex { OFF, LONG_EDGE, SHORT_EDGE }

/** Everything the layout editor controls. Stored per printer profile and per history entry. */
data class LayoutConfig(
    var paper: Paper = Paper.A4,
    var customWmm: Float = 100f,
    var customHmm: Float = 150f,
    var landscape: Boolean = false,
    var marginL: Float = 6f,
    var marginT: Float = 6f,
    var marginR: Float = 6f,
    var marginB: Float = 6f,
    var scaleMode: ScaleMode = ScaleMode.FIT,
    var scalePct: Int = 100,
    var offsetX: Float = 0f,
    var offsetY: Float = 0f,
    var nUp: Int = 1,
    var autoRotate: Boolean = true,
    var color: Boolean = true,
    var dpi: Int = 0,
    var copies: Int = 1,
    var duplex: Duplex = Duplex.OFF,
    var pageRange: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("paper", paper.name).put("customWmm", customWmm.toDouble()).put("customHmm", customHmm.toDouble())
        .put("landscape", landscape)
        .put("marginL", marginL.toDouble()).put("marginT", marginT.toDouble())
        .put("marginR", marginR.toDouble()).put("marginB", marginB.toDouble())
        .put("scaleMode", scaleMode.name).put("scalePct", scalePct)
        .put("offsetX", offsetX.toDouble()).put("offsetY", offsetY.toDouble())
        .put("nUp", nUp).put("autoRotate", autoRotate).put("color", color).put("dpi", dpi)
        .put("copies", copies).put("duplex", duplex.name).put("pageRange", pageRange)

    companion object {
        fun fromJson(o: JSONObject?): LayoutConfig {
            if (o == null) return LayoutConfig()
            return LayoutConfig(
                paper = Paper.of(o.optString("paper")),
                customWmm = o.optDouble("customWmm", 100.0).toFloat(),
                customHmm = o.optDouble("customHmm", 150.0).toFloat(),
                landscape = o.optBoolean("landscape"),
                marginL = o.optDouble("marginL", 6.0).toFloat(),
                marginT = o.optDouble("marginT", 6.0).toFloat(),
                marginR = o.optDouble("marginR", 6.0).toFloat(),
                marginB = o.optDouble("marginB", 6.0).toFloat(),
                scaleMode = runCatching { ScaleMode.valueOf(o.optString("scaleMode", "FIT")) }.getOrDefault(ScaleMode.FIT),
                scalePct = o.optInt("scalePct", 100),
                offsetX = o.optDouble("offsetX", 0.0).toFloat(),
                offsetY = o.optDouble("offsetY", 0.0).toFloat(),
                nUp = o.optInt("nUp", 1),
                autoRotate = o.optBoolean("autoRotate", true),
                color = o.optBoolean("color", true),
                dpi = o.optInt("dpi", 0),
                copies = o.optInt("copies", 1),
                duplex = runCatching { Duplex.valueOf(o.optString("duplex", "OFF")) }.getOrDefault(Duplex.OFF),
                pageRange = o.optString("pageRange", "")
            )
        }
    }
}

/** A saved printer: connection, detected identity, the driver bound to it and its default layout. */
data class PrinterProfile(
    var id: String = UUID.randomUUID().toString(),
    var name: String = "",
    var connection: Connection = Connection.WIFI,
    var protocol: Protocol = Protocol.IPP,
    var host: String = "",
    var port: Int = 631,
    var path: String = "ipp/print",
    var usbVid: Int = 0,
    var usbPid: Int = 0,
    var deviceId: String = "",
    var make: String = "",
    var model: String = "",
    var driverId: String = "",
    var tlsPin: String = "",
    var layout: LayoutConfig = LayoutConfig(),
    var updatedAt: Long = System.currentTimeMillis(),
    var deleted: Boolean = false
) {
    fun address(): String = when (protocol) {
        Protocol.USB -> "USB %04x:%04x".format(usbVid, usbPid)
        Protocol.IPP -> "ipp://$host:$port/$path"
        Protocol.IPPS -> "ipps://$host:$port/$path"
        Protocol.RAW -> "raw://$host:$port"
        Protocol.LPR -> "lpr://$host:$port/$path"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("connection", connection.name).put("protocol", protocol.name)
        .put("host", host).put("port", port).put("path", path)
        .put("usbVid", usbVid).put("usbPid", usbPid)
        .put("deviceId", deviceId).put("make", make).put("model", model)
        .put("driverId", driverId).put("tlsPin", tlsPin)
        .put("layout", layout.toJson()).put("updatedAt", updatedAt).put("deleted", deleted)

    companion object {
        fun fromJson(o: JSONObject): PrinterProfile = PrinterProfile(
            id = o.optString("id"), name = o.optString("name"),
            connection = runCatching { Connection.valueOf(o.optString("connection")) }.getOrDefault(Connection.WIFI),
            protocol = runCatching { Protocol.valueOf(o.optString("protocol")) }.getOrDefault(Protocol.IPP),
            host = o.optString("host"), port = o.optInt("port", 631), path = o.optString("path", "ipp/print"),
            usbVid = o.optInt("usbVid"), usbPid = o.optInt("usbPid"),
            deviceId = o.optString("deviceId"), make = o.optString("make"), model = o.optString("model"),
            driverId = o.optString("driverId"), tlsPin = o.optString("tlsPin"),
            layout = LayoutConfig.fromJson(o.optJSONObject("layout")),
            updatedAt = o.optLong("updatedAt"), deleted = o.optBoolean("deleted")
        )
    }
}

/** One print job in the history list. */
data class HistoryItem(
    var id: String = UUID.randomUUID().toString(),
    var time: Long = System.currentTimeMillis(),
    var title: String = "",
    var kind: String = "",
    var printerId: String = "",
    var printerName: String = "",
    var sheets: Int = 0,
    var copies: Int = 1,
    var ok: Boolean = true,
    var message: String = "",
    var layout: LayoutConfig = LayoutConfig(),
    /** Local copy of the printed source (device-local path, used for reprint). */
    var files: List<String> = emptyList(),
    var updatedAt: Long = System.currentTimeMillis(),
    var deleted: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("time", time).put("title", title).put("kind", kind)
        .put("printerId", printerId).put("printerName", printerName)
        .put("sheets", sheets).put("copies", copies).put("ok", ok).put("message", message)
        .put("layout", layout.toJson()).put("files", JSONArray(files))
        .put("updatedAt", updatedAt).put("deleted", deleted)

    companion object {
        fun fromJson(o: JSONObject): HistoryItem {
            val f = o.optJSONArray("files")
            return HistoryItem(
                id = o.optString("id"), time = o.optLong("time"), title = o.optString("title"),
                kind = o.optString("kind"), printerId = o.optString("printerId"),
                printerName = o.optString("printerName"), sheets = o.optInt("sheets"),
                copies = o.optInt("copies", 1), ok = o.optBoolean("ok", true), message = o.optString("message"),
                layout = LayoutConfig.fromJson(o.optJSONObject("layout")),
                files = if (f == null) emptyList() else (0 until f.length()).map { f.optString(it) },
                updatedAt = o.optLong("updatedAt"), deleted = o.optBoolean("deleted")
            )
        }
    }
}
