package com.kareem.quiettorrent

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Tiny in-app translation: t("English", "عربي") */
class Tr(val ar: Boolean) {
    operator fun invoke(en: String, arabic: String): String = if (ar) arabic else en
}

val LocalTr = staticCompositionLocalOf { Tr(true) }

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val mode by Repo.theme.collectAsStateWithLifecycle()
    val lang by Repo.lang.collectAsStateWithLifecycle()
    val dark = when (mode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    val ctx = LocalContext.current
    val scheme = if (Build.VERSION.SDK_INT >= 31) {
        if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    } else {
        if (dark) darkColorScheme() else lightColorScheme()
    }
    val view = LocalView.current
    SideEffect {
        val w = (view.context as? Activity)?.window
        if (w != null) {
            val c = WindowCompat.getInsetsController(w, view)
            c.isAppearanceLightStatusBars = !dark
            c.isAppearanceLightNavigationBars = !dark
        }
    }
    val rtl = lang == "ar"
    CompositionLocalProvider(
        LocalTr provides Tr(rtl),
        LocalLayoutDirection provides (if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr)
    ) {
        MaterialTheme(colorScheme = scheme) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content)
        }
    }
}

// ---------------- permissions ----------------

@Composable
fun rememberStorageGranted(): State<Boolean> {
    val granted = remember { mutableStateOf(Environment.isExternalStorageManager()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { granted.value = Environment.isExternalStorageManager() }
    return granted
}

fun openStorageSettings(ctx: Context) {
    try {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")))
    } catch (e: Exception) {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
    }
}

fun openNotificationSettings(ctx: Context) {
    ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName))
}

fun openBatterySettings(ctx: Context) {
    ctx.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")))
}

/** content://...tree/primary:Download/Torrents  ->  /storage/emulated/0/Download/Torrents */
fun treeToPath(tree: Uri): String? {
    val docId = DocumentsContract.getTreeDocumentId(tree)
    val parts = docId.split(":", limit = 2)
    val rel = parts.getOrElse(1) { "" }
    return if (parts[0] == "primary") "${Environment.getExternalStorageDirectory().absolutePath}/$rel"
    else "/storage/${parts[0]}/$rel"
}

// ---------------- formatting ----------------

fun fmtSize(ctx: Context, bytes: Long): String = Formatter.formatShortFileSize(ctx, bytes)

fun fmtEta(sec: Long, ar: Boolean): String {
    if (sec <= 0) return ""
    if (sec > 99L * 3600) return "∞"
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    val hh = if (ar) "س" else "h"
    val mm = if (ar) "د" else "m"
    val ss = if (ar) "ث" else "s"
    return when {
        h > 0 -> "$h$hh $m$mm"
        m > 0 -> "$m$mm $s$ss"
        else -> "$s$ss"
    }
}

fun fmtLimit(kb: Int, t: Tr): String = when {
    kb <= 0 -> t("Unlimited", "بلا حد")
    kb >= 1000 -> "${kb / 1000} MB/s"
    else -> "$kb KB/s"
}

// ---------------- crash / exit diagnostics ----------------

fun lastCrash(ctx: Context): String = try {
    File(ctx.filesDir, "crash.txt").takeIf { it.exists() }?.readText() ?: ""
} catch (e: Exception) { "" }

/** Why the app process ended recently (crash, killed by the system, ...). */
fun exitHistory(ctx: Context): List<String> = try {
    val am = ctx.getSystemService(ActivityManager::class.java)
    val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    am.getHistoricalProcessExitReasons(ctx.packageName, 0, 6).map { i ->
        val reason = when (i.reason) {
            ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            else -> "reason=${i.reason}"
        }
        "${fmt.format(Date(i.timestamp))}  $reason  ${i.description ?: ""}"
    }
} catch (e: Exception) { emptyList() }

/** If the previous process died from a native crash, switch to the safe (POSIX) disk mode once. */
fun autoSafeMode(ctx: Context) {
    try {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val last = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return
        val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (last.timestamp > p.getLong("handledExit", 0L) && last.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
            p.edit().putLong("handledExit", last.timestamp).apply()
            if (!Repo.posixDisk.value) {
                Repo.setPosixDisk(true)
                Repo.addLog("Native crash detected on the previous run: switched to compatible disk mode automatically")
            }
        }
    } catch (e: Exception) { /* diagnostics only */ }
}
