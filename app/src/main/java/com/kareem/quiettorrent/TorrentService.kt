package com.kareem.quiettorrent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import org.libtorrent4j.AlertListener
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.SaveResumeDataAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.bdecode_node
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.sha1_hash
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that owns the libtorrent session.
 * - silent, low-priority notification
 * - queue: at most Repo.maxActive torrents download at the same time, in list order
 * - pause = remove from session (files stay), start = queue again
 * - stops itself (and releases the wake lock) when nothing is queued or downloading
 */
class TorrentService : Service() {

    private class Run(val hash: String, val at: Long, var fixed: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var session: SessionManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val lastSave = mutableMapOf<String, Long>()
    private class CheckStart(val at: Long, val progress: Float)
    private val checkStart = mutableMapOf<String, CheckStart>()
    private val connects = AtomicInteger()
    private val peerErrors = AtomicInteger()
    @Volatile private var lastPeerError = ""

    private val alertListener = object : AlertListener {
        override fun types(): IntArray = intArrayOf(
            AlertType.TORRENT_ERROR.swig(), AlertType.TORRENT_PAUSED.swig(), AlertType.TORRENT_RESUMED.swig(),
            AlertType.TORRENT_CHECKED.swig(), AlertType.METADATA_RECEIVED.swig(), AlertType.METADATA_FAILED.swig(),
            AlertType.FILE_ERROR.swig(), AlertType.TRACKER_ANNOUNCE.swig(), AlertType.TRACKER_REPLY.swig(),
            AlertType.TRACKER_WARNING.swig(), AlertType.TRACKER_ERROR.swig(), AlertType.DHT_BOOTSTRAP.swig(),
            AlertType.LISTEN_SUCCEEDED.swig(), AlertType.LISTEN_FAILED.swig(), AlertType.PEER_CONNECT.swig(),
            AlertType.PEER_ERROR.swig(), AlertType.UDP_ERROR.swig(), AlertType.STORAGE_MOVED_FAILED.swig(),
            AlertType.SESSION_ERROR.swig(), AlertType.SAVE_RESUME_DATA.swig()
        )

        override fun alert(alert: Alert<*>) {
            try {
                when (alert.type()) {
                    AlertType.PEER_CONNECT -> connects.incrementAndGet()
                    AlertType.PEER_ERROR -> { peerErrors.incrementAndGet(); lastPeerError = alert.message() }
                    AlertType.SAVE_RESUME_DATA -> saveResume(alert as SaveResumeDataAlert)
                    AlertType.TORRENT_CHECKED -> {
                        Repo.addLog("TORRENT_CHECKED: ${alert.message()}")
                        // the (slow) file check is done: save its result now so it never has to be repeated
                        (alert as? TorrentAlert<*>)?.handle()?.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
                    }
                    else -> Repo.addLog("${alert.type().name}: ${alert.message()}")
                }
            } catch (e: Throwable) { /* never let a log line break the alert thread */ }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Repo.init(this)
        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification("Quiet Torrent"),
            if (android.os.Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (loop?.isActive != true) loop = scope.launch { run() }
        return START_STICKY
    }

    private suspend fun run() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quiettorrent:dl").apply { acquire() }
        var cmdJob: Job? = null
        try {
            val s = SessionManager(false)
            session = s
            s.addListener(alertListener)
            val sp = SettingsPack()
            sp.setBoolean(settings_pack.bool_types.enable_ip_notifier.swigValue(), false)
            sp.setBoolean(settings_pack.bool_types.announce_to_all_trackers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(), true)
            sp.setBoolean(settings_pack.bool_types.validate_https_trackers.swigValue(), false)
            sp.setInteger(settings_pack.int_types.alert_queue_size.swigValue(), 5000)
            // faster re-checks of big files: more outstanding blocks and several hashing threads
            sp.setInteger(settings_pack.int_types.checking_mem_usage.swigValue(), 2048)
            sp.setInteger(settings_pack.int_types.hashing_threads.swigValue(), Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            sp.activeDownloads(20)
            sp.activeSeeds(20)
            sp.activeLimit(100)
            val params = SessionParams(sp)
            // POSIX disk I/O avoids the memory-mapped-file crashes seen on Android storage
            if (Repo.posixDisk.value) params.setPosixDiskIO()
            s.start(params)
            Repo.addLog("disk mode: " + if (Repo.posixDisk.value) "POSIX (compatible)" else "memory-mapped")
            Repo.addLog("session started")

            cmdJob = scope.launch {
                Repo.commands.collect { (cmd, id) ->
                    try { handleCommand(s, cmd, id) } catch (e: Exception) { Repo.addLog("command $cmd failed: ${e.message}") }
                }
            }

            val running = mutableMapOf<String, Run>() // item id -> what we added to the session
            var appliedLimits = Pair(-1, -1)

            while (currentCoroutineContext().isActive) {
                val items = Repo.items.value

                // speed limits (live)
                val lim = Pair(Repo.dlLimitKb.value, Repo.ulLimitKb.value)
                if (lim != appliedLimits) {
                    s.applySettings(SettingsPack().downloadRateLimit(lim.first * 1024).uploadRateLimit(lim.second * 1024))
                    appliedLimits = lim
                }

                // network policy
                val netOk = !Repo.wifiOnly.value || onUnmetered()
                if (netOk && s.isPaused) s.resume()
                if (!netOk && !s.isPaused) s.pause()

                // deleted by the user -> drop from session, then delete files if asked
                running.keys.filter { id -> items.none { it.id == id } }.forEach { id ->
                    running.remove(id)?.let { r -> s.find(hashOf(r.hash))?.let { s.remove(it) } }
                }
                if (Repo.pendingDeletes.isNotEmpty()) {
                    delay(300)
                    while (true) { val f = Repo.pendingDeletes.poll() ?: break; f.deleteRecursively() }
                }
                // paused / errored -> drop from session (files are kept)
                items.filter { (it.state == State.PAUSED || it.state == State.ERROR) && it.id in running }.forEach { item ->
                    val r = running.remove(item.id)
                    val h = r?.let { s.find(hashOf(it.hash)) }
                    if (h != null) {
                        val saving = try { h.status().state().name == "DOWNLOADING" } catch (e: Exception) { false }
                        if (saving) {
                            try { h.saveResumeData(TorrentHandle.SAVE_INFO_DICT) } catch (e: Exception) { /* best effort */ }
                            delay(600) // let the resume data reach disk before the torrent leaves the session
                        }
                        s.remove(h)
                    }
                }

                // queue: start as many queued torrents as free slots allow, in list order
                val active = items.filter { it.state == State.DOWNLOADING }
                val queued = items.filter { it.state == State.QUEUED }
                val slots = (Repo.maxActive.value - active.size).coerceAtLeast(0)
                queued.take(slots).forEach {
                    Repo.update(it.id) { i -> if (i.state == State.QUEUED) i.copy(state = State.DOWNLOADING) else i }
                }

                // start / poll everything that is DOWNLOADING
                Repo.items.value.filter { it.state == State.DOWNLOADING }.forEach { item ->
                    try {
                        pollItem(s, item, running)
                    } catch (e: Exception) {
                        Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = e.message ?: "error") }
                    }
                }

                Repo.dhtNodes.value = s.dhtNodes()
                Repo.diag.value = "connect attempts: ${connects.get()} • peer errors: ${peerErrors.get()}" +
                        (if (lastPeerError.isNotEmpty()) " (last: $lastPeerError)" else "") +
                        " • DHT: ${s.dhtNodes()} • session: ${if (s.isPaused) "paused" else "running"}"

                val now = Repo.items.value
                val downloading = now.filter { it.state == State.DOWNLOADING }
                val queuedCount = now.count { it.state == State.QUEUED }
                if (downloading.isEmpty() && queuedCount == 0) break

                val ar = Repo.lang.value == "ar"
                val speedTxt = Formatter.formatShortFileSize(this, downloading.sumOf { it.speed })
                val text = if (!netOk) (if (ar) "في انتظار Wi-Fi" else "Waiting for Wi-Fi")
                else if (ar) "${downloading.size} يُحمَّل • ⬇ $speedTxt/s" + (if (queuedCount > 0) " • $queuedCount في الانتظار" else "")
                else "${downloading.size} downloading • ⬇ $speedTxt/s" + (if (queuedCount > 0) " • $queuedCount queued" else "")
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
                delay(1500)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // engine failed to start / crashed: show it instead of silently doing nothing
            Repo.addLog("ENGINE FAILURE: ${e.javaClass.simpleName} ${e.message ?: ""}")
            Repo.items.value.filter { it.state == State.DOWNLOADING || it.state == State.QUEUED }.forEach { item ->
                Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = "engine: ${e.javaClass.simpleName} ${e.message ?: ""}") }
            }
        } finally {
            cmdJob?.cancel()
            stopSelf()
        }
    }

    private fun pollItem(s: SessionManager, item: TorrentItem, running: MutableMap<String, Run>) {
        val handle = s.find(hashOf(item.hash))
        if (handle == null) {
            val r = running[item.id]
            // add is async: give it a few seconds before trying again
            if (r == null || System.currentTimeMillis() - r.at > 20_000) {
                startTorrent(s, item)
                running[item.id] = Run(item.hash, System.currentTimeMillis())
            }
            return
        }
        val st = handle.status()
        val run = running[item.id]
        if (run != null && !run.fixed) {
            run.fixed = true
            val ti = handle.torrentFile()
            // tracker URLs: the ones saved with the torrent, or re-read from the saved .torrent file
            var extra = item.trackers
            if (!item.isMagnet && extra.isEmpty()) {
                extra = try { Bencode.trackers(File(item.source).readBytes()) } catch (e: Exception) { emptyList() }
                if (extra.isNotEmpty()) Repo.setTrackers(item.id, extra)
            }
            val before = handle.trackers().size
            extra.forEach { handle.addTracker(AnnounceEntry(it)) }
            Repo.addLog(
                "torrent ready: ${item.name} | trackers from libtorrent=$before, added from file=${extra.size}, " +
                        "now=${handle.trackers().size} private=${ti?.isPrivate} " +
                        "state=${st.state().name} flags=0x${Integer.toHexString(st.flags().to_int())}"
            )
            handle.forceReannounce()
            handle.forceDHTAnnounce()
        }
        val err = st.errorCode()
        if (err.isError) {
            running.remove(item.id)
            s.remove(handle)
            Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = err.message) }
        } else if (st.isFinished) {
            running.remove(item.id)
            s.remove(handle) // keep files, stop seeding -> quiet
            Repo.resumeFile(item.hash).delete()
            Repo.update(item.id) {
                it.copy(state = State.DONE, progress = 1f, speed = 0, peers = 0, info = "", name = st.name().ifEmpty { it.name })
            }
        } else {
            val ar = Repo.lang.value == "ar"
            val info = when (st.state().name) {
                "DOWNLOADING_METADATA" -> if (ar) "جلب بيانات التورنت من الشبكة…" else "Fetching torrent metadata…"
                "CHECKING_FILES", "CHECKING_RESUME_DATA" -> {
                    val now = System.currentTimeMillis()
                    val c0 = checkStart.getOrPut(item.id) { CheckStart(now, st.progress()) }
                    val secs = (now - c0.at) / 1000.0
                    val doneBytes = (st.progress() - c0.progress) * st.totalWanted()
                    val speed = if (secs >= 4) doneBytes / secs else 0.0
                    val left = if (speed > 1) ((1f - st.progress()) * st.totalWanted() / speed).toLong() else 0L
                    (if (ar) "فحص الملفات… " else "Checking files… ") + "${(st.progress() * 100).toInt()}%" +
                            (if (speed > 1) " • ${Formatter.formatShortFileSize(this, speed.toLong())}/s • ~${fmtEta(left, ar)}" else "")
                }
                "ALLOCATING" -> if (ar) "تجهيز الملفات…" else "Allocating files…"
                else -> if (st.numPeers() == 0)
                    (if (ar) "بحث عن مصادر…" else "Looking for peers…") + trackerSummary(handle, ar)
                else ""
            }
            val nowMs = System.currentTimeMillis()
            if (st.state().name == "DOWNLOADING" && nowMs - (lastSave[item.id] ?: 0L) > 30_000 && handle.needSaveResumeData()) {
                lastSave[item.id] = nowMs
                handle.saveResumeData(TorrentHandle.SAVE_INFO_DICT)
            }
            Repo.update(item.id) {
                it.copy(
                    progress = st.progress(), size = st.totalWanted(), name = st.name().ifEmpty { it.name },
                    speed = st.downloadPayloadRate().toLong(), peers = st.numPeers(), info = info
                )
            }
        }
    }

    /** one line per tracker: host + ok / failed (with the tracker's message) */
    private fun trackerSummary(h: TorrentHandle, ar: Boolean): String = try {
        if (h.trackers().isEmpty()) {
            val priv = h.torrentFile()?.isPrivate == true
            "\n" + when {
                priv && ar -> "⚠ تورنت خاص وبدون tracker: لن يجد مصادر. أعد تحميل ملف .torrent من الموقع وأنت مسجّل دخول، أو اضغط على التورنت ← «إضافة رابط tracker»."
                priv -> "⚠ Private torrent with no tracker: it cannot find peers. Re-download the .torrent from the site while logged in, or tap the torrent → “Add tracker URL”."
                ar -> "بدون trackers (يعتمد على DHT فقط)"
                else -> "No trackers (DHT only)"
            }
        } else {
        val lines = h.trackers().take(4).map { t ->
            val ep = t.endpoints().firstOrNull()?.infohashV1()
            val state = when {
                ep == null -> "…"
                ep.updating() -> "⟳"
                ep.fails().toInt() > 0 -> "✗ ${ep.message()}"
                else -> "✓"
            }
            "${t.url().substringAfter("://").take(38)}  $state"
        }
        if (lines.isEmpty()) "" else "\n" + lines.joinToString("\n")
        }
    } catch (e: Exception) { "" }

    private fun handleCommand(s: SessionManager, cmd: String, id: String) {
        val item = Repo.items.value.firstOrNull { it.id == id } ?: return
        val h = s.find(hashOf(item.hash)) ?: return
        when (cmd) {
            "reannounce" -> { h.forceReannounce(); h.forceDHTAnnounce(); Repo.addLog("reannounce: ${item.name}") }
            "recheck" -> { h.forceRecheck(); Repo.addLog("recheck: ${item.name}") }
            "addtracker" -> {
                item.trackers.forEach { h.addTracker(AnnounceEntry(it)) }
                h.forceReannounce()
                Repo.addLog("trackers added (${item.trackers.size}): ${item.name}")
            }
        }
    }

    private fun startTorrent(s: SessionManager, item: TorrentItem) {
        val dir = File(item.savePath).apply { mkdirs() }
        // running out of space while writing is a classic cause of native crashes: refuse to start instead
        val need = (item.size * (1f - item.progress)).toLong()
        if (item.size > 0 && need > 0) {
            val free = StatFs(dir.path).availableBytes
            if (free < need + 100L * 1024 * 1024) {
                val ar = Repo.lang.value == "ar"
                val msg = if (ar) "مساحة التخزين غير كافية: المطلوب ${Formatter.formatShortFileSize(this, need)} والمتاح ${Formatter.formatShortFileSize(this, free)}"
                else "Not enough free storage: need ${Formatter.formatShortFileSize(this, need)}, available ${Formatter.formatShortFileSize(this, free)}"
                throw IllegalStateException(msg)
            }
        }
        val resumed = readResume(item)
        val p: add_torrent_params
        if (resumed != null) {
            p = resumed
            if (!item.isMagnet) p.set_ti(TorrentInfo(File(item.source)).swig())
            Repo.addLog("resuming from saved state: ${item.name}")
        } else if (item.isMagnet) {
            val ec = error_code()
            p = libtorrent.parse_magnet_uri(item.source, ec)
            if (p.getName().isEmpty()) p.setName(item.hash)
            if (ec.value() != 0) throw IllegalArgumentException("bad magnet: ${ec.message()}")
        } else {
            p = add_torrent_params()
            p.set_ti(TorrentInfo(File(item.source)).swig())
        }
        p.setSave_path(dir.absolutePath)
        var flags = p.getFlags()
        flags = flags.and_(TorrentFlags.PAUSED.inv())
        flags = flags.and_(TorrentFlags.AUTO_MANAGED.inv())
        p.setFlags(flags)
        s.swig().async_add_torrent(p)
        Repo.addLog("added: ${item.name}")
    }

    private fun readResume(item: TorrentItem): add_torrent_params? = try {
        val f = Repo.resumeFile(item.hash)
        if (!f.exists()) null else {
            val buf = Vectors.bytes2byte_vector(f.readBytes())
            val node = bdecode_node()
            val ec = error_code()
            if (bdecode_node.bdecode(buf, node, ec) != 0) null else {
                ec.clear()
                val rp = libtorrent.read_resume_data(node, ec)
                if (ec.value() != 0) null else rp
            }
        }
    } catch (e: Throwable) { null }

    private fun saveResume(a: SaveResumeDataAlert) {
        try {
            val hash = a.handle().infoHash().toHex()
            val data = Vectors.byte_vector2bytes(libtorrent.write_resume_data(a.params().swig()).bencode())
            val f = Repo.resumeFile(hash)
            f.parentFile?.mkdirs()
            val tmp = File(f.path + ".tmp")
            tmp.writeBytes(data)
            tmp.renameTo(f)
        } catch (e: Throwable) {
            Repo.addLog("resume save failed: ${e.message}")
        }
    }

    private fun hashOf(hex: String): Sha1Hash {
        val b = ByteArray(hex.length shr 1) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return Sha1Hash(sha1_hash(Vectors.bytes2byte_vector(b)))
    }

    private fun onUnmetered(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        // not metered = Wi-Fi / ethernet, also when a VPN runs on top of them
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null); enableVibration(false); setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Quiet Torrent")
            .setContentText(text)
            .setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE
                )
            ).build()

    override fun onDestroy() {
        scope.cancel()
        val s = session
        session = null
        // stop() blocks while the native session shuts down -> never on the main thread
        Thread { runCatching { s?.stop() } }.start()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 1
    }
}
