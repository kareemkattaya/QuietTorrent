package com.kareem.quiettorrent

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

enum class Screen { LIST, SETTINGS, LOG }

class MainActivity : ComponentActivity() {
    private val incoming = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Repo.init(this)
        handle(intent)
        setContent { AppTheme { AppRoot(incoming) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        i?.data?.takeIf { it.scheme == "magnet" }?.let { incoming.value = it.toString() }
    }
}

@Composable
fun AppRoot(incoming: MutableState<String?>) {
    var screen by remember { mutableStateOf(Screen.LIST) }
    BackHandler(enabled = screen != Screen.LIST) {
        screen = if (screen == Screen.LOG) Screen.SETTINGS else Screen.LIST
    }
    when (screen) {
        Screen.LIST -> ListScreen(incoming, onSettings = { screen = Screen.SETTINGS })
        Screen.SETTINGS -> SettingsScreen(onBack = { screen = Screen.LIST }, onLog = { screen = Screen.LOG })
        Screen.LOG -> LogScreen(onBack = { screen = Screen.SETTINGS })
    }
}
