package com.printbridge.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.printbridge.app.core.Connection
import com.printbridge.app.core.Protocol
import com.printbridge.app.driver.DeviceIdentity
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.ArrayDeque
import javax.net.SocketFactory

/**
 * Routes printer traffic over the link the profile was saved with. A phone can be on Wi-Fi and a
 * USB-Ethernet adapter at once; binding makes sure the job leaves through the right interface.
 */
class NetBinder(ctx: Context) {
    private val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Suppress("DEPRECATION")
    fun network(conn: Connection): Network? {
        val want = if (conn == Connection.ETHERNET) NetworkCapabilities.TRANSPORT_ETHERNET else NetworkCapabilities.TRANSPORT_WIFI
        // The active network is the one Android will bind to; an older handle from allNetworks can fail with EPERM.
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(want) == true) return active
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(want) == true }
    }

    fun has(conn: Connection): Boolean = network(conn) != null

    /** Which IP link is the default right now: used to label discovered printers. */
    fun activeTransport(): Connection {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        return if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) Connection.ETHERNET else Connection.WIFI
    }

    fun socket(conn: Connection, host: String, port: Int, timeoutMs: Int = 6000): Socket {
        val net = network(conn)
        val s = try {
            (net?.socketFactory ?: SocketFactory.getDefault()).createSocket()
        } catch (e: java.io.IOException) {
            // Binding failed (EPERM on a stale handle): the default route is fine only when it is the same link.
            if (net == null || activeTransport() != conn) throw e
            SocketFactory.getDefault().createSocket()
        }
        s.connect(InetSocketAddress(host, port), timeoutMs)
        return s
    }

    fun open(conn: Connection, url: URL): HttpURLConnection =
        (network(conn)?.openConnection(url) ?: url.openConnection()) as HttpURLConnection

    /** Plain download helper (driver catalog). Uses the default network. */
    fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode} for $url")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }
}

/** A printer seen on the network before the user saves it. */
data class FoundPrinter(
    val name: String, val host: String, val port: Int, val protocol: Protocol,
    val path: String, val identity: DeviceIdentity?, val connection: Connection
) { val key: String get() = "$host:$port" }

/** mDNS / DNS-SD discovery of IPP, IPPS, JetDirect and LPD printers on Wi-Fi or Ethernet. */
class Discovery(ctx: Context, private val binder: NetBinder) {
    private val app = ctx.applicationContext
    private val nsd = app.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var lock: WifiManager.MulticastLock? = null
    private val listeners = ArrayList<NsdManager.DiscoveryListener>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var onFound: ((FoundPrinter) -> Unit)? = null

    fun start(cb: (FoundPrinter) -> Unit) {
        stop()
        onFound = cb
        lock = runCatching { wifi.createMulticastLock("printbridge").apply { setReferenceCounted(false); acquire() } }.getOrNull()
        for (type in TYPES) {
            val l = object : NsdManager.DiscoveryListener {
                override fun onStartDiscoveryFailed(t: String, e: Int) {}
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onServiceLost(i: NsdServiceInfo) {}
                override fun onServiceFound(i: NsdServiceInfo) { enqueue(i) }
            }
            runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l); listeners += l }
        }
    }

    fun stop() {
        listeners.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        listeners.clear()
        synchronized(queue) { queue.clear(); resolving = false }
        runCatching { lock?.release() }
        lock = null
        onFound = null
    }

    /** NsdManager only resolves one service at a time on older Android versions, so resolves are serialised. */
    private fun enqueue(i: NsdServiceInfo) { synchronized(queue) { queue.add(i) }; pump() }

    @Suppress("DEPRECATION")
    private fun pump() {
        val next = synchronized(queue) {
            if (resolving || queue.isEmpty()) return
            resolving = true
            queue.poll()
        }
        val done = { synchronized(queue) { resolving = false }; pump() }
        runCatching {
            nsd.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(i: NsdServiceInfo, e: Int) { done() }
                override fun onServiceResolved(i: NsdServiceInfo) { runCatching { report(i) }; done() }
            })
        }.onFailure { done() }
    }

    @Suppress("DEPRECATION")
    private fun report(i: NsdServiceInfo) {
        val host = i.host?.hostAddress ?: return
        val txt = HashMap<String, String>()
        i.attributes?.forEach { (k, v) -> txt[k.lowercase()] = v?.toString(Charsets.UTF_8) ?: "" }
        val type = i.serviceType ?: ""
        val protocol = when {
            type.contains("_ipps") -> Protocol.IPPS
            type.contains("_ipp") -> Protocol.IPP
            type.contains("_pdl-datastream") -> Protocol.RAW
            else -> Protocol.LPR
        }
        val mfg = txt["usb_mfg"] ?: ""
        val mdl = txt["usb_mdl"] ?: ""
        val product = (txt["ty"] ?: txt["product"]?.trim('(', ')') ?: "")
        val cmd = ArrayList<String>()
        (txt["usb_cmd"] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { cmd += it }
        (txt["pdl"] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { cmd += it }
        val identity = when {
            mfg.isNotBlank() || mdl.isNotBlank() -> DeviceIdentity(mfg, mdl, cmd, "MFG:$mfg;MDL:$mdl;CMD:${cmd.joinToString(",")};")
            product.isNotBlank() -> DeviceIdentity.fromProduct(product, cmd)
            else -> null
        }
        val path = (txt["rp"] ?: if (protocol == Protocol.LPR) "lp" else "ipp/print").trimStart('/')
        onFound?.invoke(FoundPrinter(i.serviceName ?: host, host, i.port, protocol, path, identity, binder.activeTransport()))
    }

    companion object {
        val TYPES = listOf("_ipp._tcp", "_ipps._tcp", "_pdl-datastream._tcp", "_printer._tcp")
    }
}
