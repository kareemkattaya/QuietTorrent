package com.kareem.quiettorrent

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import org.libtorrent4j.TorrentInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

enum class State { QUEUED, DOWNLOADING, PAUSED, DONE, ERROR }

data class TorrentItem(
    val id: String,
    val name: String,
    val source: String,      // magnet uri or path of the copied .torrent file
    val isMagnet: Boolean,
    val savePath: String,
    val hash: String,        // info-hash, hex
    val state: State = State.QUEUED,
    val progress: Float = 0f,
    val size: Long = 0L,
    val speed: Long = 0L,    // bytes/sec, live only
    val peers: Int = 0,      // live only
    val info: String = "",   // live status / tracker / error text
    val trackers: List<String> = emptyList(), // extra tracker URLs added by the user (persisted)
)

/** Shared state between the UI and the service (same process). */
object Repo {
    val items = MutableStateFlow<List<TorrentItem>>(emptyList())

    // ---- settings ----
    val lang = MutableStateFlow("ar")          // "ar" | "en"
    val theme = MutableStateFlow(0)            // 0 system, 1 light, 2 dark
    val maxActive = MutableStateFlow(1)        // 1 = one after another
    val wifiOnly = MutableStateFlow(false)
    val askFolder = MutableStateFlow(true)     // ask for save location every time
    val lastFolder = MutableStateFlow("")
    val dlLimitKb = MutableStateFlow(0)        // 0 = unlimited
    val ulLimitKb = MutableStateFlow(0)
    val onboarded = MutableStateFlow(false)
    val posixDisk = MutableStateFlow(false)    // false = fast memory-mapped I/O; true = slower but safest POSIX I/O

    // ---- live info ----
    val dhtNodes = MutableStateFlow(0L)
    val diag = MutableStateFlow("")
    val log = MutableStateFlow<List<String>>(emptyList())

    /** UI -> service commands: ("reannounce" | "recheck") to item id */
    val commands = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 16)

    /** files to delete once the service has removed the torrent from the session */
    val pendingDeletes = ConcurrentLinkedQueue<File>()

    private var file: File? = null
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val app = ctx.applicationContext
        file = File(app.filesDir, "queue.json")
        val p = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs = p
        lang.value = p.getString("lang", "ar") ?: "ar"
        theme.value = p.getInt("theme", 0)
        maxActive.value = p.getInt("max", if (p.getBoolean("seq", true)) 1 else 3)
        wifiOnly.value = p.getBoolean("wifi", false)
        askFolder.value = p.getBoolean("ask", true)
        lastFolder.value = p.getString("last", "") ?: ""
        dlLimitKb.value = p.getInt("dl", 0)
        ulLimitKb.value = p.getInt("ul", 0)
        onboarded.value = p.getBoolean("onboarded", false)
        posixDisk.value = p.getBoolean("posix", false)
        items.value = load()
        autoSafeMode(app) // a native crash on the previous run switches to the safe disk mode
    }

    fun setLang(v: String) { lang.value = v; prefs?.edit()?.putString("lang", v)?.apply() }
    fun setTheme(v: Int) { theme.value = v; prefs?.edit()?.putInt("theme", v)?.apply() }
    fun setMaxActive(v: Int) { maxActive.value = v; prefs?.edit()?.putInt("max", v)?.apply() }
    fun setWifiOnly(v: Boolean) { wifiOnly.value = v; prefs?.edit()?.putBoolean("wifi", v)?.apply() }
    fun setAskFolder(v: Boolean) { askFolder.value = v; prefs?.edit()?.putBoolean("ask", v)?.apply() }
    fun setLastFolder(v: String) { lastFolder.value = v; prefs?.edit()?.putString("last", v)?.apply() }
    fun setDlLimit(v: Int) { dlLimitKb.value = v; prefs?.edit()?.putInt("dl", v)?.apply() }
    fun setUlLimit(v: Int) { ulLimitKb.value = v; prefs?.edit()?.putInt("ul", v)?.apply() }
    fun setPosixDisk(v: Boolean) { posixDisk.value = v; prefs?.edit()?.putBoolean("posix", v)?.apply() }
    fun setOnboarded(v: Boolean) { onboarded.value = v; prefs?.edit()?.putBoolean("onboarded", v)?.apply() }

    // ---------- log ----------

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun addLog(line: String) {
        log.value = (log.value + "${timeFmt.format(Date())}  $line").takeLast(300)
    }

    fun clearLog() { log.value = emptyList() }

    // ---------- state changes ----------

    @Synchronized
    fun update(id: String, f: (TorrentItem) -> TorrentItem) {
        var changed = false
        items.value = items.value.map {
            if (it.id == id) { val n = f(it); if (n.state != it.state) changed = true; n } else it
        }
        if (changed) save() // progress ticks are not persisted -> less disk work
    }

    fun pause(id: String) = update(id) {
        if (it.state == State.QUEUED || it.state == State.DOWNLOADING) it.copy(state = State.PAUSED, speed = 0, peers = 0, info = "") else it
    }

    fun resume(id: String) = update(id) {
        if (it.state == State.PAUSED || it.state == State.ERROR) it.copy(state = State.QUEUED, info = "") else it
    }

    fun reannounce(id: String) { commands.tryEmit("reannounce" to id) }
    fun recheck(id: String) { commands.tryEmit("recheck" to id) }

    /** delta -1 = up, +1 = down */
    @Synchronized
    fun move(id: String, delta: Int) {
        val l = items.value.toMutableList()
        val i = l.indexOfFirst { it.id == id }
        if (i < 0) return
        val j = (i + delta).coerceIn(0, l.lastIndex)
        val x = l.removeAt(i)
        l.add(j, x)
        items.value = l
        save()
    }

    @Synchronized
    fun moveToTop(id: String) {
        val l = items.value.toMutableList()
        val i = l.indexOfFirst { it.id == id }
        if (i < 0) return
        l.add(0, l.removeAt(i))
        items.value = l
        save()
    }

    @Synchronized
    fun addTracker(id: String, url: String): Boolean {
        val u = url.trim()
        if (!(u.startsWith("http://") || u.startsWith("https://") || u.startsWith("udp://"))) return false
        items.value = items.value.map { if (it.id == id && u !in it.trackers) it.copy(trackers = it.trackers + u) else it }
        save()
        return true
    }

    @Synchronized
    fun persist() { save() }

    @Synchronized
    fun setTrackers(id: String, urls: List<String>) {
        items.value = items.value.map { if (it.id == id) it.copy(trackers = urls) else it }
        save()
    }

    fun applyTrackers(id: String) { commands.tryEmit("addtracker" to id) }

    /** libtorrent fast-resume data of a torrent (lets it continue without re-checking every file) */
    fun resumeFile(hash: String): File = File(file?.parentFile ?: File("."), "resume2/$hash.resume")

    @Synchronized
    fun remove(id: String, deleteFiles: Boolean) {
        val item = items.value.firstOrNull { it.id == id } ?: return
        resumeFile(item.hash).delete()
        if (!item.isMagnet) File(item.source).delete()
        items.value = items.value.filterNot { it.id == id }
        save()
        if (deleteFiles) {
            val n = item.name
            // never build a path from an empty / traversal name: it could point at the whole folder
            if (n.isNotBlank() && n != "." && n != ".." && !n.contains('/') && item.savePath.length > 8) {
                val f = File(item.savePath, n)
                if (item.state == State.DOWNLOADING) pendingDeletes.add(f) else f.deleteRecursively()
            }
        }
    }

    @Synchronized
    private fun add(item: TorrentItem) { items.value = items.value + item; save() }

    // ---------- adding ----------

    fun addMagnet(ctx: Context, magnet: String, savePath: String): Boolean {
        init(ctx)
        val m = magnet.trim()
        val hash = magnetHash(m) ?: return false
        if (items.value.any { it.hash == hash }) return false
        val name = Regex("[?&]dn=([^&]+)").find(m)?.groupValues?.get(1)
            ?.let { Uri.decode(it.replace('+', ' ')) } ?: hash.take(10)
        add(TorrentItem(UUID.randomUUID().toString(), name, m + PUBLIC_TRACKERS, true, savePath, hash))
        return true
    }

    fun addTorrentFile(ctx: Context, uri: Uri, savePath: String): Boolean {
        init(ctx)
        val id = UUID.randomUUID().toString()
        val f = File(ctx.filesDir, "$id.torrent")
        return try {
            ctx.contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
            val ti = TorrentInfo(f)
            val hash = ti.infoHash().toHex()
            if (items.value.any { it.hash == hash }) { f.delete(); return false }
            // read the tracker URLs ourselves: they are re-added explicitly when the torrent starts
            val urls = Bencode.trackers(f.readBytes())
            add(TorrentItem(id, ti.name(), f.absolutePath, false, savePath, hash, size = ti.totalSize(), trackers = urls))
            true
        } catch (e: Exception) { f.delete(); false }
    }

    // ---------- helpers ----------

    // extra public trackers appended to magnets to find peers faster
    private const val PUBLIC_TRACKERS =
        "&tr=udp%3A%2F%2Ftracker.opentrackr.org%3A1337%2Fannounce" +
        "&tr=udp%3A%2F%2Fopen.stealth.si%3A80%2Fannounce" +
        "&tr=udp%3A%2F%2Ftracker.torrent.eu.org%3A451%2Fannounce" +
        "&tr=udp%3A%2F%2Fexodus.desync.com%3A6969%2Fannounce"

    private fun magnetHash(m: String): String? {
        val x = Regex("xt=urn:btih:([A-Za-z0-9]+)").find(m)?.groupValues?.get(1) ?: return null
        return when (x.length) { 40 -> x.lowercase(); 32 -> base32ToHex(x); else -> null }
    }

    private fun base32ToHex(s: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var bits = 0; var v = 0
        val sb = StringBuilder()
        for (c in s.uppercase()) {
            v = ((v shl 5) or alphabet.indexOf(c)) and 0xFFFF
            bits += 5
            if (bits >= 8) { bits -= 8; sb.append("%02x".format((v shr bits) and 0xFF)) }
        }
        return sb.toString()
    }

    private fun save() {
        val arr = JSONArray()
        items.value.forEach {
            arr.put(JSONObject().put("id", it.id).put("name", it.name).put("source", it.source)
                .put("magnet", it.isMagnet).put("path", it.savePath).put("hash", it.hash)
                .put("state", it.state.name).put("size", it.size).put("progress", it.progress.toDouble())
                .put("trackers", JSONArray(it.trackers)))
        }
        file?.writeText(arr.toString())
    }

    private fun load(): List<TorrentItem> = try {
        val arr = JSONArray(file!!.takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            TorrentItem(o.getString("id"), o.getString("name"), o.getString("source"), o.getBoolean("magnet"),
                o.getString("path"), o.getString("hash"), State.valueOf(o.getString("state")),
                o.optDouble("progress", 0.0).toFloat(), o.optLong("size", 0),
                trackers = o.optJSONArray("trackers")?.let { a -> (0 until a.length()).map { i -> a.getString(i) } } ?: emptyList())
        }
    } catch (e: Exception) { emptyList() }
}
