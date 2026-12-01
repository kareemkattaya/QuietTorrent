package com.kareem.quiettorrent

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.libtorrent4j.TorrentInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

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
    val info: String = "",   // live status / error text
)

/** Shared state between the UI and the service (same process). */
object Repo {
    val items = MutableStateFlow<List<TorrentItem>>(emptyList())
    val sequential = MutableStateFlow(true)
    val wifiOnly = MutableStateFlow(false)
    val dhtNodes = MutableStateFlow(0L)

    private var file: File? = null
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun init(ctx: Context) {
        if (file != null) return
        val app = ctx.applicationContext
        file = File(app.filesDir, "queue.json")
        prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        sequential.value = prefs!!.getBoolean("seq", true)
        wifiOnly.value = prefs!!.getBoolean("wifi", false)
        items.value = load()
    }

    fun setSequential(v: Boolean) { sequential.value = v; prefs?.edit()?.putBoolean("seq", v)?.apply() }
    fun setWifiOnly(v: Boolean) { wifiOnly.value = v; prefs?.edit()?.putBoolean("wifi", v)?.apply() }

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

    @Synchronized
    fun remove(id: String) {
        items.value.firstOrNull { it.id == id }?.takeIf { !it.isMagnet }?.let { File(it.source).delete() }
        items.value = items.value.filterNot { it.id == id }
        save()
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
            add(TorrentItem(id, ti.name(), f.absolutePath, false, savePath, hash, size = ti.totalSize()))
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
                .put("state", it.state.name).put("size", it.size).put("progress", it.progress.toDouble()))
        }
        file?.writeText(arr.toString())
    }

    private fun load(): List<TorrentItem> = try {
        val arr = JSONArray(file!!.takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            TorrentItem(o.getString("id"), o.getString("name"), o.getString("source"), o.getBoolean("magnet"),
                o.getString("path"), o.getString("hash"), State.valueOf(o.getString("state")),
                o.optDouble("progress", 0.0).toFloat(), o.optLong("size", 0))
        }
    } catch (e: Exception) { emptyList() }
}
