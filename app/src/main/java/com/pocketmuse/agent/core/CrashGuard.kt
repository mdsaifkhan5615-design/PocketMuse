package com.pocketmuse.agent.core

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Installs a synchronous crash logger so any uncaught exception is persisted immediately
 * and shown on next launch instead of silently closing the app.
 */
object CrashGuard {

    private const val CRASH_FILE = "last_crash.txt"
    private const val TAG = "PocketMuseCrash"

    fun install(context: Context) {
        val appCtx = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            saveCrash(appCtx, thread.name, throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun saveCrash(context: Context, source: String, throwable: Throwable) {
        runCatching {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val report = "[$ts] ($source)\n${throwable.javaClass.name}: ${throwable.message}\n\n${sw.toString().take(3000)}"
            Log.e(TAG, report)
            File(context.filesDir, CRASH_FILE).writeText(report)
        }
    }

    fun consumeLastCrash(context: Context): String? {
        return runCatching {
            val f = File(context.filesDir, CRASH_FILE)
            if (!f.exists()) return null
            val text = f.readText().trim()
            f.delete()
            text.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }
}
