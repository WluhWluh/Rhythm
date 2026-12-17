/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import androidx.core.content.pm.PackageInfoCompat
import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.activities.CrashActivity // Import CrashActivity
import kotlin.system.exitProcess

object CrashReporter {

    private const val TAG = "CrashReporter"

    /**
     * Bounds crash logs before persisting them or sending them across Binder to [CrashActivity].
     * 32K UTF-16 chars (~64 KB) stays well below Android's 1 MB Binder limit even for deep
     * [StackOverflowError] traces (which otherwise kill `:crash_process` with
     * `TransactionTooLargeException`).
     */
    internal const val MAX_CRASH_LOG_CHARS = 32_768
    private lateinit var appSettings: AppSettings // Declare AppSettings

    fun init(application: Application) {
        appSettings = AppSettings.getInstance(application) // Initialize AppSettings
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            if (isRuntimeShutdownThrowable(throwable)) {
                Log.w(TAG, "Ignoring uncaught exception during runtime shutdown on thread ${thread.name}")
                return@setDefaultUncaughtExceptionHandler
            }

            var appVersion = "Unknown"
            try {
                val packageInfo = application.packageManager.getPackageInfo(application.packageName, 0)
                val versionCode = PackageInfoCompat.getLongVersionCode(packageInfo)
                appVersion = "${packageInfo.versionName} ($versionCode)"
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get package info", e)
            }

            val manufacturer = android.os.Build.MANUFACTURER
            val model = android.os.Build.MODEL
            val sdkInt = android.os.Build.VERSION.SDK_INT
            val release = android.os.Build.VERSION.RELEASE

            val builder = StringBuilder()
            builder.append("=== Rhythm App Crash Report ===\n")
            builder.append("Time: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())}\n")
            builder.append("App Version: $appVersion\n")
            builder.append("Device: $manufacturer $model\n")
            builder.append("Android Version: $release (API $sdkInt)\n")
            builder.append("Thread: ${thread.name}\n")
            builder.append("===============================\n\n")
            val recentPlaybackEvents = runCatching {
                chromahub.rhythm.app.util.diagnostics.PlaybackDiagnosticsLog.snapshotRecentEvents()
            }.getOrDefault(emptyList())
            if (recentPlaybackEvents.isNotEmpty()) {
                builder.append("--- Recent Playback Events (${recentPlaybackEvents.size}/${chromahub.rhythm.app.util.diagnostics.PlaybackDiagnosticsLog.MAX_BREADCRUMBS}) ---\n")
                for (event in recentPlaybackEvents) {
                    builder.append(event).append('\n')
                }
                builder.append('\n')
            }
            builder.append(Log.getStackTraceString(throwable))
            val crashLog = truncateCrashLog(builder.toString())

            Log.e(TAG, "Uncaught exception on thread ${thread.name}: $crashLog")
            // Isolate persistence and IPC failures so an uncaught exception always reaches process
            // termination below instead of leaving the crashed process wedged.
            try {
                appSettings.addCrashLogEntry(crashLog) // Add to crash log history
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to save crash log entry", t)
            }
            try {
                CrashActivity.start(application.applicationContext, crashLog) // Start CrashActivity
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start CrashActivity", t)
            }
            // Terminate the crashed process to ensure a clean restart
            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(1)
        }
    }


    private fun isRuntimeShutdownThrowable(throwable: Throwable?): Boolean {
        var cause = throwable
        while (cause != null) {
            val message = cause.message
            if (message != null && (
                message.contains("Thread starting during runtime shutdown") ||
                message.contains("Runtime shutdown in progress")
            )) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    /**
     * Keeps both the head (header, exception type, top frames) and tail (entry/cause frames)
     * when a trace exceeds [maxChars], returning a string of length at most [maxChars].
     */
    internal fun truncateCrashLog(
        crashLog: String,
        maxChars: Int = MAX_CRASH_LOG_CHARS
    ): String {
        if (maxChars <= 0) return ""
        if (crashLog.length <= maxChars) return crashLog

        val maxMarker = "\n\n... [truncated ${crashLog.length} chars] ...\n\n"
        val available = maxChars - maxMarker.length
        if (available < 2) return crashLog.take(maxChars)

        val headBudget = available / 2
        val tailBudget = available - headBudget

        var headEnd = headBudget
        val headNewline = crashLog.lastIndexOf('\n', headBudget)
        if (headNewline >= headBudget / 2) {
            headEnd = headNewline
        }

        val rawTailStart = crashLog.length - tailBudget
        var tailStart = rawTailStart
        val tailNewline = crashLog.indexOf('\n', rawTailStart)
        if (tailNewline in rawTailStart..(rawTailStart + tailBudget / 2) && tailNewline + 1 < crashLog.length) {
            tailStart = tailNewline + 1
        }

        if (tailStart <= headEnd) return crashLog.take(maxChars)

        val omitted = tailStart - headEnd
        val marker = "\n\n... [truncated $omitted chars] ...\n\n"
        return crashLog.substring(0, headEnd) + marker + crashLog.substring(tailStart)
    }

    fun testCrash() {
        throw RuntimeException("This is a test crash generated by the app for demonstration purposes.")
    }

}
