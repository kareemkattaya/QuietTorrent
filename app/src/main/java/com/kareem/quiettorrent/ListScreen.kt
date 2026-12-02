package com.kareem.quiettorrent

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ListScreen(incoming: MutableState<String?>, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val t = LocalTr.current
    val all by Repo.items.collectAsStateWithLifecycle()
    val dht by Repo.dhtNodes.collectAsStateWithLifecycle()
    val onboarded by Repo.onboarded.collectAsStateWithLifecycle()
    val askFolder by Repo.askFolder.collectAsStateWithLifecycle()
    val lastFolder by Repo.lastFolder.collectAsStateWithLifecycle()
    val storageOk by rememberStorageGranted()

    var tab by remember { mutableIntStateOf(0) }
    var showAdd by remember { mutableStateOf(false) }
    var magnetText by remember { mutableStateOf("") }
    var pendingMagnet by remember { mutableStateOf<String?>(null) }
    var pendingFile by remember { mutableStateOf<Uri?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }
    var trackerForId by remember { mutableStateOf<String?>(null) }
    var trackerText by remember { mutableStateOf("") }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()
    fun startEngine() = ContextCompat.startForegroundService(ctx, Intent(ctx, TorrentService::class.java))

    fun addTo(path: String) {
        val ok = pendingMagnet?.let { Repo.addMagnet(ctx, it, path) }
            ?: pendingFile?.let { Repo.addTorrentFile(ctx, it, path) } ?: false
        if (ok) { Repo.setLastFolder(path); startEngine() }
        else toast(t("Could not add (invalid or duplicate)", "تعذّرت الإضافة (غير صالح أو مكرر)"))
        pendingMagnet = null
        pendingFile = null
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val path = tree?.let { treeToPath(it) }
        if (path != null) addTo(path) else { pendingMagnet = null; pendingFile = null }
    }

    fun proceed() {
        if (!Environment.isExternalStorageManager()) {
            toast(t("Allow access to all files, then try again", "اسمح بالوصول لكل الملفات ثم أعد المحاولة"))
            openStorageSettings(ctx)
            pendingMagnet = null
            pendingFile = null
            return
        }
        if (!askFolder && lastFolder.isNotEmpty()) addTo(lastFolder) else folderPicker.launch(null)
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { pendingFile = uri; proceed() }
    }

    // first launch: explain + request permissions
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!Environment.isExternalStorageManager()) openStorageSettings(ctx)
    }

    // magnet: link opened from the browser
    LaunchedEffect(incoming.value) {
        incoming.value?.let { pendingMagnet = it; incoming.value = null; proceed() }
    }

    val queuedIds = all.filter { it.state == State.QUEUED }.map { it.id }
    val shown = when (tab) {
        1 -> all.filter { it.state != State.DONE }
        2 -> all.filter { it.state == State.DONE }
        else -> all
    }
    val downloading = all.filter { it.state == State.DOWNLOADING }

    Scaffold(floatingActionButton = {
        FloatingActionButton(onClick = { showAdd = true }) { Icon(Icons.Filled.Add, contentDescription = t("Add", "إضافة")) }
    }) { pad ->
        Column(Modifier.padding(pad)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.ic_logo), contentDescription = null, modifier = Modifier.size(34.dp))
                Spacer(Modifier.width(10.dp))
                Text("Quiet Torrent", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, contentDescription = t("Settings", "الإعدادات")) }
            }

            if (!storageOk) {
                Card(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clickable { openStorageSettings(ctx) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Text(
                        t("Storage access is not allowed yet. Tap to allow it.", "إذن الوصول للملفات غير مفعّل. اضغط هنا لتفعيله."),
                        Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }

            Text(
                "⬇ ${fmtSize(ctx, downloading.sumOf { it.speed })}/s  •  ${downloading.size} " + t("active", "نشط") + "  •  DHT $dht",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            TabRow(selectedTabIndex = tab) {
                listOf(t("All", "الكل"), t("Active", "نشط"), t("Completed", "مكتمل")).forEachIndexed { i, label ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
                }
            }

            if (shown.isEmpty()) {
                Text(
                    t("Nothing here. Tap + to add a torrent.", "لا يوجد شيء هنا. اضغط + لإضافة تورنت."),
                    Modifier.fillMaxWidth().padding(32.dp), color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(shown, key = { it.id }) { item ->
                    TorrentRow(item, queuedIds.indexOf(item.id) + 1, onClick = { selectedId = item.id }, onToggle = {
                        if (item.state == State.PAUSED || item.state == State.ERROR) { Repo.resume(item.id); startEngine() }
                        else Repo.pause(item.id)
                    })
                }
            }
        }
    }

    // ---------- add dialog ----------
    if (showAdd) {
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text(t("Add torrent", "إضافة تورنت")) },
            text = {
                Column {
                    OutlinedTextField(magnetText, { magnetText = it }, label = { Text(t("Magnet link", "رابط magnet")) }, minLines = 2)
                    Row {
                        TextButton(onClick = { clipboard.getText()?.text?.let { magnetText = it } }) { Text(t("Paste", "لصق")) }
                        TextButton(onClick = { showAdd = false; filePicker.launch(arrayOf("*/*")) }) { Text(t("Choose .torrent file", "اختر ملف .torrent")) }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (magnetText.isNotBlank()) {
                        pendingMagnet = magnetText.trim(); magnetText = ""; showAdd = false; proceed()
                    }
                }) { Text(t("Next", "التالي")) }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text(t("Cancel", "إلغاء")) } }
        )
    }

    // ---------- torrent actions / details ----------
    val sel = all.firstOrNull { it.id == selectedId }
    if (sel != null) {
        AlertDialog(
            onDismissRequest = { selectedId = null },
            title = { Text(sel.name, maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        t("Path", "المسار") + ": ${sel.savePath}\n" +
                                t("Size", "الحجم") + ": ${fmtSize(ctx, sel.size)}  •  ${(sel.progress * 100).toInt()}%\n" +
                                t("Peers", "المصادر") + ": ${sel.peers}  •  ⬇ ${fmtSize(ctx, sel.speed)}/s\n" +
                                "Hash: ${sel.hash}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    if (sel.state == State.PAUSED || sel.state == State.ERROR) {
                        ActionRow(t("Start", "تشغيل")) { Repo.resume(sel.id); startEngine(); selectedId = null }
                    }
                    if (sel.state == State.QUEUED || sel.state == State.DOWNLOADING) {
                        ActionRow(t("Pause", "إيقاف مؤقت")) { Repo.pause(sel.id); selectedId = null }
                    }
                    if (sel.state == State.DOWNLOADING) {
                        ActionRow(t("Force re-announce", "إعادة الإعلان للمصادر (Reannounce)")) { Repo.reannounce(sel.id); selectedId = null }
                        ActionRow(t("Force re-check", "إعادة فحص الملفات")) { Repo.recheck(sel.id); selectedId = null }
                    }
                    if (sel.state != State.DONE) {
                        ActionRow(t("Move to top of queue", "نقل لأول الطابور")) { Repo.moveToTop(sel.id) }
                        ActionRow(t("Move up", "تحريك لأعلى")) { Repo.move(sel.id, -1) }
                        ActionRow(t("Move down", "تحريك لأسفل")) { Repo.move(sel.id, 1) }
                    }
                    ActionRow(t("Add tracker URL…", "إضافة رابط tracker…")) { trackerForId = sel.id; selectedId = null }
                    ActionRow(t("Remove…", "حذف…")) { confirmDeleteId = sel.id; selectedId = null }
                }
            },
            confirmButton = { TextButton(onClick = { selectedId = null }) { Text(t("Close", "إغلاق")) } }
        )
    }

    // ---------- add tracker ----------
    if (trackerForId != null) {
        val clip = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { trackerForId = null; trackerText = "" },
            title = { Text(t("Add tracker URL", "إضافة رابط tracker")) },
            text = {
                Column {
                    Text(
                        t("Paste the announce URL (for private trackers it contains your passkey).",
                            "الصق رابط الـ announce (في التراكرات الخاصة يحتوي على الـ passkey الخاص بك)."),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(trackerText, { trackerText = it }, label = { Text("http(s):// or udp://") }, minLines = 2)
                    TextButton(onClick = { clip.getText()?.text?.let { trackerText = it } }) { Text(t("Paste", "لصق")) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = trackerForId
                    if (id != null) {
                        if (Repo.addTracker(id, trackerText)) Repo.applyTrackers(id)
                        else toast(t("Invalid URL", "رابط غير صالح"))
                    }
                    trackerForId = null; trackerText = ""
                }) { Text(t("Add", "إضافة")) }
            },
            dismissButton = { TextButton(onClick = { trackerForId = null; trackerText = "" }) { Text(t("Cancel", "إلغاء")) } }
        )
    }

    // ---------- delete confirmation ----------
    val del = all.firstOrNull { it.id == confirmDeleteId }
    if (del != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text(t("Remove torrent", "حذف التورنت")) },
            text = {
                Column {
                    Text(del.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(8.dp))
                    ActionRow(t("Remove from list (keep files)", "حذف من القائمة (مع إبقاء الملفات)")) { Repo.remove(del.id, false); confirmDeleteId = null }
                    ActionRow(t("Remove and delete files", "حذف من القائمة وحذف الملفات")) { Repo.remove(del.id, true); confirmDeleteId = null }
                }
            },
            confirmButton = { TextButton(onClick = { confirmDeleteId = null }) { Text(t("Cancel", "إلغاء")) } }
        )
    }

    // ---------- first launch ----------
    if (!onboarded) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(t("Welcome to Quiet Torrent", "أهلاً بك في Quiet Torrent")) },
            text = {
                Text(
                    t(
                        "To download torrents the app needs:\n• Access to all files, to save downloads in the folder you choose.\n• Notifications, to run quietly in the background.",
                        "لتحميل التورنت يحتاج التطبيق إلى:\n• الوصول لكل الملفات، لحفظ التحميلات في المجلد الذي تختاره.\n• الإشعارات، ليعمل بهدوء في الخلفية."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    Repo.setOnboarded(true)
                    if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else if (!Environment.isExternalStorageManager()) openStorageSettings(ctx)
                }) { Text(t("Allow", "السماح")) }
            },
            dismissButton = { TextButton(onClick = { Repo.setOnboarded(true) }) { Text(t("Later", "لاحقاً")) } }
        )
    }
}

@Composable
private fun ActionRow(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(label, Modifier.fillMaxWidth())
    }
}

@Composable
private fun TorrentRow(item: TorrentItem, queuePos: Int, onClick: () -> Unit, onToggle: () -> Unit) {
    val ctx = LocalContext.current
    val t = LocalTr.current
    val pct = (item.progress * 100).toInt()
    val color: Color = when (item.state) {
        State.DOWNLOADING -> MaterialTheme.colorScheme.primary
        State.DONE -> MaterialTheme.colorScheme.tertiary
        State.ERROR -> MaterialTheme.colorScheme.error
        State.PAUSED -> MaterialTheme.colorScheme.outline
        State.QUEUED -> MaterialTheme.colorScheme.secondary
    }
    val status = when (item.state) {
        State.QUEUED -> t("Queued", "في الانتظار") + " #$queuePos"
        State.DOWNLOADING -> "⬇ ${fmtSize(ctx, item.speed)}/s • $pct% • ${item.peers} " + t("peers", "مصدر")
        State.PAUSED -> t("Paused", "متوقف") + " • $pct%"
        State.DONE -> t("Completed", "مكتمل") + " ✓ • " + fmtSize(ctx, item.size)
        State.ERROR -> t("Error", "خطأ")
    }
    val eta = if (item.state == State.DOWNLOADING && item.speed > 0 && item.size > 0)
        fmtEta(((item.size * (1f - item.progress)) / item.speed).toLong(), t.ar) else ""

    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth(), color = color)
                Spacer(Modifier.height(4.dp))
                Row {
                    Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = color)
                    if (eta.isNotEmpty()) Text(eta, style = MaterialTheme.typography.bodySmall)
                }
                if (item.info.isNotEmpty()) {
                    Text(
                        item.info, style = MaterialTheme.typography.bodySmall,
                        color = if (item.state == State.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (item.state != State.DONE) {
                IconButton(onClick = onToggle) {
                    if (item.state == State.PAUSED || item.state == State.ERROR)
                        Icon(Icons.Filled.PlayArrow, contentDescription = t("Start", "تشغيل"))
                    else Text("⏸", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}
