package com.kareem.quiettorrent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private val incoming = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Repo.init(this)
        handle(intent)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { App(incoming) } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        i?.data?.takeIf { it.scheme == "magnet" }?.let { incoming.value = it.toString() }
    }
}

/** content://...tree/primary:Download/Torrents  ->  /storage/emulated/0/Download/Torrents */
private fun treeToPath(tree: Uri): String? {
    val docId = DocumentsContract.getTreeDocumentId(tree)
    val parts = docId.split(":", limit = 2)
    val rel = parts.getOrElse(1) { "" }
    return if (parts[0] == "primary") "${Environment.getExternalStorageDirectory().absolutePath}/$rel"
    else "/storage/${parts[0]}/$rel"
}

@Composable
fun App(incoming: MutableState<String?>) {
    val ctx = LocalContext.current
    val items by Repo.items.collectAsStateWithLifecycle()
    val seq by Repo.sequential.collectAsStateWithLifecycle()
    val wifi by Repo.wifiOnly.collectAsStateWithLifecycle()

    var showAdd by remember { mutableStateOf(false) }
    var magnetText by remember { mutableStateOf("") }
    var pendingMagnet by remember { mutableStateOf<String?>(null) }
    var pendingFile by remember { mutableStateOf<Uri?>(null) }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // 2) user picked the destination folder -> only now the torrent is queued
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val path = tree?.let { treeToPath(it) }
        if (path != null) {
            val ok = pendingMagnet?.let { Repo.addMagnet(ctx, it, path) }
                ?: pendingFile?.let { Repo.addTorrentFile(ctx, it, path) } ?: false
            if (ok) ContextCompat.startForegroundService(ctx, Intent(ctx, TorrentService::class.java))
            else toast("تعذّرت الإضافة (رابط/ملف غير صالح أو مكرر)")
        }
        pendingMagnet = null; pendingFile = null
    }

    fun askFolder() {
        if (!Environment.isExternalStorageManager()) {
            toast("اسمح بالوصول لكل الملفات ثم أعد المحاولة")
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
            pendingMagnet = null; pendingFile = null
            return
        }
        folderPicker.launch(null)
    }

    // 1) pick a .torrent file, then ask for the folder
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { pendingFile = uri; askFolder() }
    }

    // magnet: link opened from browser
    LaunchedEffect(incoming.value) {
        incoming.value?.let { pendingMagnet = it; incoming.value = null; askFolder() }
    }

    Scaffold(floatingActionButton = {
        FloatingActionButton(onClick = { showAdd = true }) { Text("+") }
    }) { pad ->
        Column(Modifier.padding(pad).padding(16.dp)) {
            Text("Quiet Torrent", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            SettingRow("تحميل واحد بعد الآخر", seq) { Repo.setSequential(it) }
            SettingRow("Wi-Fi فقط", wifi) { Repo.setWifiOnly(it) }
            TextButton(onClick = {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(ctx.packageName))
                    ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
                else toast("الاستثناء مفعّل بالفعل")
            }) { Text("استثناء من توفير البطارية") }
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxSize()) {
                items(items, key = { it.id }) { t ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                        Text(t.name, maxLines = 2)
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth())
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val status = when (t.state) {
                                State.QUEUED -> "في الانتظار"
                                State.DOWNLOADING -> "${(t.progress * 100).toInt()}%" +
                                        if (t.size > 0) " • ${Formatter.formatShortFileSize(ctx, t.size)}" else ""
                                State.DONE -> "تم ✓"
                                State.ERROR -> "خطأ"
                            }
                            Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { Repo.remove(t.id) }) { Text("حذف") }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) {
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("إضافة تورنت") },
            text = {
                Column {
                    OutlinedTextField(magnetText, { magnetText = it }, label = { Text("رابط magnet") }, minLines = 2)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { showAdd = false; filePicker.launch(arrayOf("*/*")) }) { Text("أو اختر ملف .torrent") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (magnetText.isNotBlank()) {
                        pendingMagnet = magnetText.trim(); magnetText = ""; showAdd = false; askFolder()
                    }
                }) { Text("التالي: اختر مكان الحفظ") }
            },
            dismissButton = { TextButton(onClick = { showAdd = false }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}
