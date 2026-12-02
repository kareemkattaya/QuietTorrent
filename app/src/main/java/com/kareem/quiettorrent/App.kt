package com.kareem.quiettorrent

import android.app.Application
import java.io.File
import java.util.Date

/** Saves the stack trace of a crash so it can be shown in Settings > Connection log. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                File(filesDir, "crash.txt").writeText("${Date()}\nthread: ${thread.name}\n" + error.stackTraceToString().take(6000))
            } catch (e: Throwable) {
                // nothing more we can do
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
