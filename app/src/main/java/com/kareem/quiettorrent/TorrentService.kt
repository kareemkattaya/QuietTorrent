package com.kareem.quiettorrent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.sha1_hash
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.swig.torrent_flags_t
import kotlinx.coroutines.*
import java.io.File

/**
 * Foreground service that owns the libtorrent session.
 * - silent, low-priority notification
 * - sequential mode: starts the next queued torrent only when none is downloading
 * - stops itself (and releases the wake lock) when the queue is empty
 */
class TorrentService : Service() {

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

        val sp = SettingsPack().apply {
            connectionsLimit(60)             // light on CPU / battery
            uploadRateLimit(150 * 1024)      // 150 KB/s upload cap, adjust to taste
            activeDownloads(-1)              // our own queue decides what runs
            activeLimit(-1)
        }
        val s = SessionManager(false)
        session = s
        s.start(SessionParams(sp))

        val inSession = mutableMapOf<String, String>() // item id -> hash

        while (currentCoroutineContext().isActive) {
            val items = Repo.items.value

            // network policy
            val netOk = !Repo.wifiOnly.value || onUnmetered()
            if (netOk && s.isPaused) s.resume()
            if (!netOk && !s.isPaused) s.pause()

            // drop torrents the user deleted
            inSession.keys.filter { id -> items.none { it.id == id } }.forEach { id ->
                s.find(hashOf(inSession.remove(id)!!))?.let { s.remove(it) }
            }

            // decide what may start
            val running = items.filter { it.state == State.DOWNLOADING }
            val queued = items.filter { it.state == State.QUEUED }
            val toStart = if (Repo.sequential.value) {
                if (running.isEmpty()) queued.take(1) else emptyList()
            } else queued
            toStart.forEach { Repo.update(it.id) { i -> i.copy(state = State.DOWNLOADING) } }

            // start / poll everything that is in DOWNLOADING
            Repo.items.value.filter { it.state == State.DOWNLOADING }.forEach { item ->
                try {
                    val handle = s.find(hashOf(item.hash))
                    if (handle == null || !handle.isValid) {
                        if (item.id !in inSession) { startTorrent(s, item); inSession[item.id] = item.hash }
                    } else {
                        val st = handle.status()
                        if (st.isFinished) {
                            s.remove(handle) // keep files, stop seeding -> quiet
                            inSession.remove(item.id)
                            Repo.update(item.id) { it.copy(state = State.DONE, progress = 1f, name = st.name().ifEmpty { it.name }) }
                        } else {
                            Repo.update(item.id) {
                                it.copy(progress = st.progress(), size = st.totalWanted(), name = st.name().ifEmpty { it.name })
                            }
                        }
                    }
                } catch (e: Exception) {
                    Repo.update(item.id) { it.copy(state = State.ERROR) }
                }
            }

            val now = Repo.items.value
            val activeCount = now.count { it.state == State.DOWNLOADING }
            val queuedCount = now.count { it.state == State.QUEUED }
            if (activeCount == 0 && queuedCount == 0) break

            val avg = now.filter { it.state == State.DOWNLOADING }.map { it.progress }.average()
            val text = if (!netOk) "في انتظار Wi-Fi" else "$activeCount يُحمَّل • $queuedCount في الانتظار" +
                    if (activeCount > 0) " • ${(avg * 100).toInt()}%" else ""
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
            delay(2000)
        }
        stopSelf()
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
        return c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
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
        runCatching { session?.stop() }
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val NOTIF_ID = 1
    }
}
