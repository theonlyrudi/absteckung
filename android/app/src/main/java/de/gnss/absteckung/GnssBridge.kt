package de.gnss.absteckung

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Brücke zwischen Web-App und Android:
 * GNSS-Empfänger über WLAN (TCP) oder Bluetooth (SPP) verbinden, NMEA-Zeilen an die Web-App liefern,
 * Empfänger im WLAN suchen, Dateien speichern, Zwischenablage lesen.
 */
class GnssBridge(private val act: MainActivity, private val web: WebView) {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val lines = ConcurrentLinkedQueue<String>()
    private val session = AtomicInteger(0)
    @Volatile private var conn: Conn? = null
    @Volatile private var closed = false

    private class Conn(val input: InputStream, val output: OutputStream, private val closer: () -> Unit) {
        fun close() { try { closer() } catch (_: Exception) {} }
    }

    private data class Target(val type: String, val host: String, val port: Int, val addr: String, val name: String)

    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    init { pump() }

    // NMEA-Zeilen gesammelt alle 200 ms an die Web-App geben
    private fun pump() {
        if (closed) return
        if (lines.isNotEmpty()) {
            val arr = JSONArray()
            var n = 0
            while (n < 500) { val l = lines.poll() ?: break; arr.put(l); n++ }
            web.evaluateJavascript("window.__native&&__native.onLines($arr)", null)
        }
        main.postDelayed({ pump() }, 200)
    }

    private fun js(code: String) = main.post { if (!closed) web.evaluateJavascript(code, null) }
    private fun state(s: String, msg: String = "") =
        js("window.__native&&__native.onState(${JSONObject.quote(s)},${JSONObject.quote(msg)})")

    fun onPermissionsResult() = js("window.__native&&__native.onPerm&&__native.onPerm()")

    fun close() {
        closed = true
        session.incrementAndGet()
        conn?.close()
        io.shutdownNow()
    }

    // ---------------- Schnittstelle für die Web-App ----------------

    @JavascriptInterface
    fun appVersion(): String = try {
        act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: ""
    } catch (_: Exception) { "" }

    /** Gekoppelte Bluetooth-Geräte als JSON; "perm" wenn Berechtigung fehlt, "off" wenn Bluetooth aus ist. */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    fun listBonded(): String {
        if (!act.hasBluetoothPermission()) { main.post { act.requestBluetoothPermission() }; return "\"perm\"" }
        val ad = act.getSystemService(BluetoothManager::class.java)?.adapter ?: return "[]"
        if (!ad.isEnabled) return "\"off\""
        val arr = JSONArray()
        for (d in ad.bondedDevices ?: emptySet()) {
            arr.put(JSONObject().put("name", d.name ?: d.address).put("addr", d.address))
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun connectTcp(host: String, port: Int, name: String) = start(Target("tcp", host.trim(), port, "", name))

    @JavascriptInterface
    fun connectBt(addr: String, name: String) = start(Target("bt", "", 0, addr, name))

    @JavascriptInterface
    fun disconnect() {
        session.incrementAndGet()
        conn?.close()
        conn = null
        state("closed")
    }

    /** Sucht im WLAN/Hotspot-Netz nach Geräten mit offenem TCP-Port; Ergebnis über __native.onScan(list). */
    @JavascriptInterface
    fun scanTcp(port: Int) {
        io.execute {
            val found = try { scan(port) } catch (_: Exception) { emptyList() }
            js("window.__native&&__native.onScan(${JSONArray(found)})")
        }
    }

    /** Rohdaten (Base64) an den Empfänger senden – z. B. für spätere NTRIP-Korrekturen. */
    @JavascriptInterface
    fun write(b64: String): Boolean = try {
        conn?.output?.let { it.write(Base64.decode(b64, Base64.DEFAULT)); it.flush(); true } ?: false
    } catch (_: Exception) { false }

    /** Speichert eine Textdatei unter Downloads/Absteckung; gibt den Pfad oder eine Fehlermeldung zurück. */
    @JavascriptInterface
    fun saveFile(name: String, mime: String, content: String): String = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Absteckung")
        }
        val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Speichern nicht möglich")
        act.contentResolver.openOutputStream(uri)!!.use { it.write(content.toByteArray(Charsets.UTF_8)) }
        "Download/Absteckung/$name"
    } catch (e: Exception) { "Fehler: " + (e.message ?: e.toString()) }

    @JavascriptInterface
    fun getClipboard(): String = try {
        val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.primaryClip?.getItemAt(0)?.coerceToText(act)?.toString() ?: ""
    } catch (_: Exception) { "" }

    // ---------------- Verbindung mit automatischem Wiederverbinden ----------------

    private fun start(t0: Target) {
        val sid = session.incrementAndGet()
        conn?.close()
        io.execute {
            var t = t0
            var attempt = 0
            while (session.get() == sid && !closed) {
                state(if (attempt == 0) "connecting" else "retry", t.name)
                try {
                    val c = open(t)
                    if (session.get() != sid) { c.close(); break }
                    conn = c
                    state("connected", t.name)
                    attempt = 0
                    read(c, sid)
                } catch (e: Exception) {
                    if (attempt == 0 && session.get() == sid) state("error", e.message ?: e.toString())
                } finally {
                    conn?.close()
                }
                if (session.get() != sid || closed) break
                attempt++
                // WLAN: nach mehreren Fehlversuchen im Netz neu suchen (IP-Adresse kann sich geändert haben)
                if (t.type == "tcp" && attempt % 3 == 0) {
                    val f = try { scan(t.port) } catch (_: Exception) { emptyList() }
                    if (f.isNotEmpty() && !f.contains(t.host)) {
                        t = t.copy(host = f[0])
                        state("host", t.host)
                    }
                }
                try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun open(t: Target): Conn {
        if (t.type == "tcp") {
            val s = Socket()
            s.connect(InetSocketAddress(t.host, t.port), 4000)
            s.soTimeout = 15000          // 15 s ohne Daten -> neu verbinden
            s.tcpNoDelay = true
            s.keepAlive = true
            return Conn(s.getInputStream(), s.getOutputStream()) { s.close() }
        }
        if (!act.hasBluetoothPermission()) {
            main.post { act.requestBluetoothPermission() }
            throw IllegalStateException("Bluetooth-Berechtigung fehlt")
        }
        val ad = act.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IllegalStateException("Kein Bluetooth")
        ad.cancelDiscovery()
        val dev = ad.getRemoteDevice(t.addr)
        val tries = listOf<() -> BluetoothSocket>(
            { dev.createRfcommSocketToServiceRecord(SPP) },
            { dev.createInsecureRfcommSocketToServiceRecord(SPP) },
            { dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(dev, 1) as BluetoothSocket }
        )
        var last: Exception? = null
        for (mk in tries) {
            try {
                val s = mk()
                s.connect()
                return Conn(s.inputStream, s.outputStream) { s.close() }
            } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("Verbindung fehlgeschlagen")
    }

    private fun read(c: Conn, sid: Int) {
        val r = BufferedReader(InputStreamReader(c.input, Charsets.ISO_8859_1), 8192)
        while (session.get() == sid && !closed) {
            val l = r.readLine() ?: break
            if (l.isNotEmpty()) lines.add(l)
            if (lines.size > 2000) lines.poll()
        }
    }

    // ---------------- Netzwerksuche ----------------

    private fun localNets(): List<Pair<Inet4Address, Int>> {
        val out = mutableListOf<Pair<Inet4Address, Int>>()
        val skip = listOf("rmnet", "ccmni", "dummy", "tun", "lo", "ip6", "sit", "clat", "v4-")
        for (ni in NetworkInterface.getNetworkInterfaces() ?: return out) {
            if (!ni.isUp || ni.isLoopback || skip.any { ni.name.startsWith(it) }) continue
            for (ia in ni.interfaceAddresses) {
                val a = ia.address
                if (a is Inet4Address && a.isSiteLocalAddress) out.add(a to ia.networkPrefixLength.toInt())
            }
        }
        return out
    }

    private fun scan(port: Int): List<String> {
        val pool = Executors.newFixedThreadPool(48)
        try {
            val jobs = mutableListOf<Callable<String?>>()
            for ((addr, prefix) in localNets()) {
                val b = addr.address
                val p = if (prefix in 24..30) prefix else 24
                val hostBits = 32 - p
                val base = ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or
                        ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
                val net = base and (-1 shl hostBits)
                val n = (1 shl hostBits) - 1
                for (i in 1 until n) {
                    val ip = net or i
                    if (ip == base) continue
                    val bytes = byteArrayOf((ip ushr 24).toByte(), (ip ushr 16).toByte(), (ip ushr 8).toByte(), ip.toByte())
                    val target = InetAddress.getByAddress(bytes)
                    jobs.add(Callable {
                        try {
                            Socket().use { s -> s.connect(InetSocketAddress(target, port), 700) }
                            target.hostAddress
                        } catch (_: Exception) { null }
                    })
                }
            }
            return pool.invokeAll(jobs, 20, TimeUnit.SECONDS)
                .mapNotNull { f -> try { if (f.isCancelled) null else f.get() } catch (_: Exception) { null } }
                .distinct()
        } finally {
            pool.shutdownNow()
        }
    }
}
