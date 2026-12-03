package com.kareem.quiettorrent

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val LIMITS = listOf(0, 100, 250, 500, 1000, 2000, 5000, 10000)

@Composable
fun SettingsScreen(onBack: () -> Unit, onLog: () -> Unit) {
    val ctx = LocalContext.current
    val t = LocalTr.current
    val lang by Repo.lang.collectAsStateWithLifecycle()
    val theme by Repo.theme.collectAsStateWithLifecycle()
    val maxActive by Repo.maxActive.collectAsStateWithLifecycle()
    val wifi by Repo.wifiOnly.collectAsStateWithLifecycle()
    val ask by Repo.askFolder.collectAsStateWithLifecycle()
    val posix by Repo.posixDisk.collectAsStateWithLifecycle()
    val dl by Repo.dlLimitKb.collectAsStateWithLifecycle()
    val ul by Repo.ulLimitKb.collectAsStateWithLifecycle()
    val storageOk by rememberStorageGranted()

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t("Back", "رجوع")) }
            Text(t("Settings", "الإعدادات"), style = MaterialTheme.typography.titleLarge)
        }

        Section(t("Language", "اللغة"))
        RadioRow("العربية", lang == "ar") { Repo.setLang("ar") }
        RadioRow("English", lang == "en") { Repo.setLang("en") }

        Section(t("Theme", "المظهر"))
        RadioRow(t("Follow system", "حسب النظام"), theme == 0) { Repo.setTheme(0) }
        RadioRow(t("Light", "فاتح"), theme == 1) { Repo.setTheme(1) }
        RadioRow(t("Dark", "داكن"), theme == 2) { Repo.setTheme(2) }

        Section(t("Downloads", "التحميل"))
        StepperRow(
            t("Simultaneous downloads", "عدد التحميلات في نفس الوقت"),
            t("1 = one after another (queue)", "1 = واحد بعد الآخر (طابور)"),
            maxActive, 1, 8
        ) { Repo.setMaxActive(it) }
        SwitchRow(t("Wi-Fi only", "Wi-Fi فقط"), null, wifi) { Repo.setWifiOnly(it) }
        SwitchRow(
            t("Ask where to save each time", "اسأل عن مكان الحفظ كل مرة"),
            t("Off: use the last folder", "عند الإيقاف: يستخدم آخر مجلد"),
            ask
        ) { Repo.setAskFolder(it) }
        SwitchRow(
            t("Compatible disk mode", "وضع تخزين متوافق"),
            t("Safest but much slower file checks. Off = fast mode. Turns on by itself after a crash. Changing it restarts the engine.",
                "الأكثر أماناً لكن فحص الملفات فيه أبطأ بكثير. الإيقاف = الوضع السريع. يتفعّل تلقائياً بعد أي crash. تغييره يعيد تشغيل المحرك."),
            posix
        ) {
            Repo.setPosixDisk(it)
            // the disk mode is chosen when the session starts: restart the engine if it is running
            if (Repo.items.value.any { i -> i.state == State.DOWNLOADING || i.state == State.QUEUED }) {
                ctx.stopService(Intent(ctx, TorrentService::class.java))
                ContextCompat.startForegroundService(ctx, Intent(ctx, TorrentService::class.java))
            }
        }
        DropdownRow(t("Download speed limit", "حد سرعة التحميل"), fmtLimit(dl, t), LIMITS.map { fmtLimit(it, t) to it }) { Repo.setDlLimit(it) }
        DropdownRow(t("Upload speed limit", "حد سرعة الرفع"), fmtLimit(ul, t), LIMITS.map { fmtLimit(it, t) to it }) { Repo.setUlLimit(it) }

        Section(t("Permissions", "الأذونات"))
        ButtonRow(
            t("Storage (all files)", "التخزين (كل الملفات)"),
            if (storageOk) t("Allowed ✓", "مفعّل ✓") else t("Not allowed", "غير مفعّل"),
            if (storageOk) t("Open", "فتح") else t("Allow", "تفعيل")
        ) { openStorageSettings(ctx) }
        ButtonRow(t("Notifications", "الإشعارات"), null, t("Open", "فتح")) { openNotificationSettings(ctx) }
        ButtonRow(
            t("Battery optimization", "توفير البطارية"),
            t("Exempt the app so downloads keep running", "استثناء التطبيق ليكمل التحميل في الخلفية"),
            t("Open", "فتح")
        ) { openBatterySettings(ctx) }

        Section(t("Diagnostics", "التشخيص"))
        ButtonRow(
            t("Connection log", "سجل الاتصال"),
            t("Tracker answers and errors, useful when there are no peers", "ردود المتتبعات والأخطاء، مفيد عند عدم وجود مصادر"),
            t("Open", "فتح")
        ) { onLog() }

        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        Text("Quiet Torrent 1.0", Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp)
    )
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun SwitchRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun StepperRow(title: String, sub: String, value: Int, min: Int, max: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = { if (value > min) onChange(value - 1) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("−") }
        Text("$value", Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = { if (value < max) onChange(value + 1) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(40.dp)) { Text("+") }
    }
}

@Composable
private fun DropdownRow(title: String, current: String, options: List<Pair<String, Int>>, onSelect: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text(current) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (label, value) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { onSelect(value); open = false })
                }
            }
        }
    }
}

@Composable
private fun ButtonRow(title: String, sub: String?, button: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        OutlinedButton(onClick = onClick) { Text(button) }
    }
}
