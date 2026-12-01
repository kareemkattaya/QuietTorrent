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
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.sha1_hash
import org.libtorrent4j.swig.torrent_flags_t
import java.io.File

/**
 * Foreground service that owns the libtorrent session.
 * - silent, low-priority notification
 * - sequential mode: starts the next queued torrent only when none is downloading
 * - pause = remove from session (files stay), start = queue again
 * - stops itself (and releases the wake lock) when nothing is queued or downloading
 */
class TorrentService : Service() {

    private class Run(val hash: String, val at: Long, var fixed: Boolean = false)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var session: SessionManager? = null
    private var wakeLock: PowerManager.WakeLock? = null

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
        try {
            val sp = SettingsPack() // library defaults (known to work); tune later
            val s = SessionManager(false)
            session = s
            s.start(SessionParams(sp))

            val running = mutableMapOf<String, Run>() // item id -> what we added to the session

            while (currentCoroutineContext().isActive) {
                val items = Repo.items.value

                // network policy
                val netOk = !Repo.wifiOnly.value || onUnmetered()
                if (netOk && s.isPaused) s.resume()
                if (!netOk && !s.isPaused) s.pause()

                // deleted by the user -> drop from session
                running.keys.filter { id -> items.none { it.id == id } }.forEach { id ->
                    running.remove(id)?.let { r -> s.find(hashOf(r.hash))?.let { s.remove(it) } }
                }
                // paused / errored -> drop from session (files are kept)
                items.filter { (it.state == State.PAUSED || it.state == State.ERROR) && it.id in running }.forEach { item ->
                    running.remove(item.id)?.let { r -> s.find(hashOf(r.hash))?.let { s.remove(it) } }
                }

                // decide what may start
                val active = items.filter { it.state == State.DOWNLOADING }
                val queued = items.filter { it.state == State.QUEUED }
                val toStart = if (Repo.sequential.value) {
                    if (active.isEmpty()) queued.take(1) else emptyList()
                } else queued
                toStart.forEach { Repo.update(it.id) { i -> if (i.state == State.QUEUED) i.copy(state = State.DOWNLOADING) else i } }

                // start / poll everything that is DOWNLOADING
                Repo.items.value.filter { it.state == State.DOWNLOADING }.forEach { item ->
                    try {
                        val handle = s.find(hashOf(item.hash))
                        if (handle == null) {
                            val r = running[item.id]
                            // add is async: give it a few seconds before trying again
                            if (r == null || System.currentTimeMillis() - r.at > 20_000) {
                                startTorrent(s, item)
                                running[item.id] = Run(item.hash, System.currentTimeMillis())
                            }
                        } else {
                            // libtorrent adds torrents paused + auto-managed; we run our own queue,
                            // so take them out of auto-management and start them explicitly
                            val run = running[item.id]
                            if (run != null && !run.fixed) {
                                handle.unsetFlags(TorrentFlags.AUTO_MANAGED)
                                handle.resume()
                                run.fixed = true
                                handle.forceReannounce()
                                handle.forceDHTAnnounce()
                            }
                            val st = handle.status()
                            val err = st.errorCode()
                            if (err.isError) {
                                running.remove(item.id)
                                s.remove(handle)
                                Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = err.message) }
                            } else if (st.isFinished) {
                                running.remove(item.id)
                                s.remove(handle) // keep files, stop seeding -> quiet
                                Repo.update(item.id) {
                                    it.copy(state = State.DONE, progress = 1f, speed = 0, peers = 0, info = "",
                                        name = st.name().ifEmpty { it.name })
                                }
                            } else {
                                val info = when (st.state().name) {
                                    "DOWNLOADING_METADATA" -> "جلب بيانات التورنت من الشبكة…"
                                    "CHECKING_FILES", "CHECKING_RESUME_DATA" -> "فحص الملفات…"
                                    "ALLOCATING" -> "تجهيز الملفات…"
                                    else -> if (st.numPeers() == 0)
                                        "بحث عن مصادر… [${st.state().name} flags=0x${Integer.toHexString(st.flags().to_int())} dht=${s.dhtNodes()} session=${if (s.isPaused) "paused" else "on"}]"
                                    else ""
                                }
                                Repo.update(item.id) {
                                    it.copy(
                                        progress = st.progress(), size = st.totalWanted(),
                                        name = st.name().ifEmpty { it.name },
                                        speed = st.downloadPayloadRate().toLong(), peers = st.numPeers(), info = info
                                    )
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = e.message ?: "خطأ") }
                    }
                }

                Repo.dhtNodes.value = s.dhtNodes()

                val now = Repo.items.value
                val downloading = now.filter { it.state == State.DOWNLOADING }
                val queuedCount = now.count { it.state == State.QUEUED }
                if (downloading.isEmpty() && queuedCount == 0) break

                val totalSpeed = downloading.sumOf { it.speed }
                val text = if (!netOk) "في انتظار Wi-Fi"
                else "${downloading.size} يُحمَّل • ⬇ ${Formatter.formatShortFileSize(this, totalSpeed)}/s" +
                        if (queuedCount > 0) " • $queuedCount في الانتظار" else ""
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
                delay(1500)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // engine failed to start / crashed: show it instead of silently doing nothing
            Repo.items.value.filter { it.state == State.DOWNLOADING || it.state == State.QUEUED }.forEach { item ->
                Repo.update(item.id) { it.copy(state = State.ERROR, speed = 0, peers = 0, info = "فشل المحرك: ${e.javaClass.simpleName} ${e.message ?: ""}") }
            }
        } finally {
            stopSelf()
        }
    }

    private fun startTorrent(s: SessionManager, item: TorrentItem) {
        val dir = File(item.savePath).apply { mkdirs() }
        if (item.isMagnet) s.download(item.source, dir, torrent_flags_t())
        else s.download(TorrentInfo(File(item.source)), dir)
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
        val ch = NotificationChannel(CHANNEL, "التحميلات", NotificationManager.IMPORTANCE_LOW).apply {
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
