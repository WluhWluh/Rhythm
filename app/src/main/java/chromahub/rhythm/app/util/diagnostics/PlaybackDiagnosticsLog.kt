/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util.diagnostics

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.infrastructure.audio.dsp.AudioPipelineTelemetry
import chromahub.rhythm.app.infrastructure.audio.karaoke.RhythmKaraokeRuntime
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.CrashReporter
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Process-wide diagnostic recorder for intermittent playback errors, transition failures, and
 * watchdog stalls that do not crash the process (and therefore never hit [CrashReporter]).
 *
 * Why dual persistence:
 * 1. [AppSettings.addCrashLogEntryWithTimestamp] surfaces reports directly inside Settings ->
 *    Crash Log History for one-tap copying without ADB, but retains only 12 entries shared with
 *    ANR/stall logs.
 * 2. A size-bounded rolling file under `files/diagnostics/playback_errors.log` (rotated to `.1`
 *    at [MAX_LOG_FILE_BYTES]) keeps older playback failures intact across logcat ring-buffer
 *    rollovers and bursts of main-thread stall reports, written asynchronously off the main thread.
 *
 * Normal playback only appends compact lines to an in-memory 64-entry ring buffer with zero disk
 * I/O until a failure actually occurs.
 */
object PlaybackDiagnosticsLog {

    private const val TAG = "PlaybackDiagnosticsLog"
    private const val DIAGNOSTICS_DIR = "diagnostics"
    private const val LOG_FILE_NAME = "playback_errors.log"
    private const val BACKUP_LOG_FILE_NAME = "playback_errors.log.1"

    internal const val MAX_BREADCRUMBS = 64
    internal const val MAX_LOG_FILE_BYTES = 256L * 1024L
    internal const val MAX_STACK_TRACE_CHARS = 10_000
    internal const val MAX_REPORT_CHARS = 16_384
    internal const val DUPLICATE_WINDOW_MS = 5_000L

    private val breadcrumbs = PlaybackBreadcrumbBuffer(MAX_BREADCRUMBS)
    private val duplicateGate = DuplicateReportGate(DUPLICATE_WINDOW_MS)
    private val fileWriteLock = Any()

    // Single daemon writer serializes append/rotate/clear without ever blocking playback callbacks
    // or preventing process shutdown.
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rhythm-playback-diag").apply { isDaemon = true }
    }

    /**
     * Engine-side snapshot supplied by `RhythmPlayerEngine` on the main looper before error
     * recovery mutates offload/rebuild flags.
     */
    data class EngineSnapshot(
        val floatA: Boolean,
        val floatB: Boolean,
        val rebuilding: Boolean,
        val transitionRunning: Boolean,
        val outgoingFinished: Boolean,
        val pendingFloatSync: Boolean,
        val offloadRequested: Boolean,
        val offloadDisabledByFailure: Boolean,
        val viperActive: Boolean,
        val driftPpm: Double?,
        val glitches: Long,
        val decoderName: String,
        val mimeType: String?,
        val sampleRateHz: Int,
        val channelCount: Int,
        val bitrate: Int,
        val pcmEncoding: Int,
        val pipeline: AudioPipelineTelemetry
    ) {
        fun formatEngineLine(): String =
            "floatA=$floatA | floatB=$floatB | rebuilding=$rebuilding | " +
                "transitionRunning=$transitionRunning | outgoingFinished=$outgoingFinished | " +
                "pendingFloatSync=$pendingFloatSync | offloadRequested=$offloadRequested | " +
                "offloadDisabledByFailure=$offloadDisabledByFailure | viperActive=$viperActive | " +
                "driftPpm=${driftPpm?.let { String.format(Locale.US, "%.1f", it) } ?: "null"} | " +
                "glitches=$glitches"

        fun formatFormatLine(): String =
            "mime=${sanitizeInline(mimeType)} | ${sampleRateHz}Hz | ${channelCount}ch | " +
                "bitrate=$bitrate | pcmEnc=${encodingName(pcmEncoding)}($pcmEncoding) | " +
                "decoder=${sanitizeInline(decoderName.ifBlank { null })}"

        fun formatPipelineLine(): String =
            "inEnc=${encodingName(pipeline.inputEncoding)}(${pipeline.inputEncoding}) | " +
                "outEnc=${encodingName(pipeline.outputEncoding)}(${pipeline.outputEncoding}) | " +
                "${pipeline.sampleRateHz}Hz | ${pipeline.channelCount}ch | " +
                "float=${pipeline.floatOutputEnabled} | fallback=${pipeline.fallbackActive} | " +
                "bitPerfect=${pipeline.bitPerfectMode}"
    }

    /**
     * Pure-data snapshot of a single track in the active queue.
     */
    data class TrackSnapshot(
        val index: Int,
        val count: Int,
        val mediaId: String?,
        val title: String?,
        val artist: String?,
        val uri: String?
    ) {
        fun formatLine(): String =
            "index=$index/$count | mediaId=${sanitizeInline(mediaId)} | " +
                "title=${sanitizeInline(title, maxLen = 120)} | " +
                "artist=${sanitizeInline(artist, maxLen = 120)} | " +
                "uri=${sanitizeInline(uri, maxLen = 240)}"
    }

    /**
     * Pre-error player/service context captured synchronously on the main thread before recovery
     * or disk persistence begins.
     */
    data class CapturedContext(
        val capturedAtMs: Long,
        val currentTrack: TrackSnapshot,
        val failingTrack: TrackSnapshot?,
        val playbackLine: String,
        val engine: EngineSnapshot?,
        val settingsLine: String,
        val karaokeLine: String,
        val outputsLine: String,
        val recentEvents: List<String>
    )

    /**
     * Pure-JVM representation of a persisted diagnostic report.
     */
    internal data class ReportPayload(
        val headerLine: String,
        val timestampMs: Long,
        val appLine: String,
        val deviceLine: String,
        val outcome: String,
        val summaryLines: List<Pair<String, String>>,
        val recentEvents: List<String>,
        val stackTrace: String?
    )

    /**
     * Appends a single-line event to the in-memory breadcrumb ring buffer. Safe to call from any
     * thread (including pure-JVM unit tests) and performs no disk I/O.
     */
    fun recordEvent(message: String, nowMs: Long = System.currentTimeMillis()) {
        breadcrumbs.record(sanitizeInline(message, maxLen = 300), nowMs)
    }

    /**
     * Appends [message] only when [value] differs from the most recently recorded value for [key].
     * Used for high-frequency state streams (such as Karaoke load polling) so only meaningful
     * transitions occupy the 64-entry ring buffer.
     */
    fun recordEventIfChanged(
        key: String,
        value: String,
        message: String = "$key $value",
        nowMs: Long = System.currentTimeMillis()
    ) {
        breadcrumbs.recordIfChanged(key, value, sanitizeInline(message, maxLen = 300), nowMs)
    }

    /**
     * Returns a chronological snapshot of the current in-memory breadcrumb buffer.
     */
    fun snapshotRecentEvents(): List<String> = breadcrumbs.snapshot()

    /**
     * Captures the live player, engine, settings, Karaoke, output-route, and breadcrumb state on
     * the caller's thread (must be the ExoPlayer application looper when [player] is non-null).
     */
    @OptIn(UnstableApi::class)
    fun captureContext(
        context: Context,
        appSettings: AppSettings,
        player: Player?,
        engine: EngineSnapshot?,
        failingIndex: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CapturedContext {
        val currentIndex = safeRead(C.INDEX_UNSET) { player?.currentMediaItemIndex ?: C.INDEX_UNSET }
        val itemCount = safeRead(0) { player?.mediaItemCount ?: 0 }
        val currentItem = safeRead<MediaItem?>(null) { player?.currentMediaItem }
        val currentTrack = snapshotTrack(currentIndex, itemCount, currentItem)
        val failingTrack = if (
            failingIndex != null &&
            failingIndex != currentIndex &&
            failingIndex in 0 until itemCount
        ) {
            snapshotTrack(failingIndex, itemCount, safeRead(null) { player?.getMediaItemAt(failingIndex) })
        } else {
            null
        }
        val playbackLine = if (player != null) {
            val state = safeRead(Player.STATE_IDLE) { player.playbackState }
            val isPlaying = safeRead(false) { player.isPlaying }
            val playWhenReady = safeRead(false) { player.playWhenReady }
            val pos = safeRead(C.TIME_UNSET) { player.currentPosition }
            val buffered = safeRead(C.TIME_UNSET) { player.bufferedPosition }
            val dur = safeRead(C.TIME_UNSET) { player.duration }
            val params = safeRead(null) { player.playbackParameters }
            val speed = params?.speed ?: appSettings.playbackSpeed.value
            val pitch = params?.pitch ?: appSettings.playbackPitch.value
            val repeatMode = safeRead(Player.REPEAT_MODE_OFF) { player.repeatMode }
            val shuffle = safeRead(false) { player.shuffleModeEnabled }
            "state=${playbackStateName(state)} | isPlaying=$isPlaying | " +
                "playWhenReady=$playWhenReady | pos=${formatMs(pos)} | " +
                "buffered=${formatMs(buffered)} | dur=${formatMs(dur)} | " +
                "speed=${String.format(Locale.US, "%.2fx", speed)} | " +
                "pitch=${String.format(Locale.US, "%.2fx", pitch)} | " +
                "repeat=${repeatModeName(repeatMode)} | shuffle=$shuffle"
        } else {
            "player=uninitialized"
        }

        return CapturedContext(
            capturedAtMs = nowMs,
            currentTrack = currentTrack,
            failingTrack = failingTrack,
            playbackLine = playbackLine,
            engine = engine,
            settingsLine = formatSettingsLine(appSettings),
            karaokeLine = runCatching { RhythmKaraokeRuntime.peekDiagnosticSummary() }
                .getOrElse { "error(${it::class.java.simpleName})" },
            outputsLine = describeActiveOutputDevices(context),
            recentEvents = breadcrumbs.snapshot()
        )
    }

    /**
     * Persists a Media3 [PlaybackException] together with its pre-recovery [captured] context.
     */
    @OptIn(UnstableApi::class)
    fun recordPlaybackError(
        context: Context,
        appSettings: AppSettings,
        error: PlaybackException,
        captured: CapturedContext,
        outcome: String,
        retryError: Throwable? = null
    ) {
        val nowMs = captured.capturedAtMs
        val rootCause = rootCauseOf(error)
        val displayTrack = captured.failingTrack ?: captured.currentTrack
        val signature = "${error.errorCode}|${rootCause::class.java.name}|${displayTrack.mediaId}|$outcome"
        val title = sanitizeInline(displayTrack.title, maxLen = 80)
        val header = "=== Playback Error: ${error.errorCodeName} — $title ==="

        val summary = buildList {
            add("Error" to "${error.errorCodeName} (${error.errorCode}) | msg=${sanitizeInline(error.message, maxLen = 300)}")
            add("RootCause" to "${rootCause::class.java.name}: ${sanitizeInline(rootCause.message, maxLen = 300)}")
            if (error is ExoPlaybackException) {
                val rendererFmt = error.rendererFormat?.let(::formatCompactMedia3Format)
                add(
                    "ExoError" to "type=${exoErrorTypeName(error.type)} (${error.type}) | " +
                        "renderer=${sanitizeInline(error.rendererName)}#${error.rendererIndex} | " +
                        "rendererFmt=${rendererFmt ?: "null"}"
                )
            }
            if (retryError != null) {
                add("RetryError" to "${retryError::class.java.name}: ${sanitizeInline(retryError.message, maxLen = 300)}")
            }
            addCommonContextLines(captured)
        }

        val rawStack = buildString {
            append(formatStackTrace(error))
            if (retryError != null) {
                append("\n--- Offload Fallback Retry Exception ---\n")
                append(formatStackTrace(retryError))
            }
        }
        persistReport(
            context = context,
            appSettings = appSettings,
            kind = "playback_error",
            signature = signature,
            payload = buildPayload(header, nowMs, outcome, summary, captured.recentEvents, rawStack)
        )
    }

    /**
     * Persists an unexpected exception thrown during a dual-deck crossfade/overlap transition.
     */
    @OptIn(UnstableApi::class)
    fun recordTransitionError(
        context: Context,
        appSettings: AppSettings,
        error: Throwable,
        player: Player?,
        engine: EngineSnapshot?,
        transitionSummary: String
    ) {
        val nowMs = System.currentTimeMillis()
        recordEvent("engine transition error ${error::class.java.simpleName}: ${error.message}", nowMs)
        val captured = captureContext(context, appSettings, player, engine, nowMs = nowMs)
        val rootCause = rootCauseOf(error)
        val title = sanitizeInline(captured.currentTrack.title, maxLen = 80)
        val header = "=== Playback Transition Error — $title ==="
        val signature = "${rootCause::class.java.name}|${captured.currentTrack.mediaId}|$transitionSummary"
        val summary = buildList {
            add("Transition" to sanitizeInline(transitionSummary, maxLen = 200))
            add("RootCause" to "${rootCause::class.java.name}: ${sanitizeInline(rootCause.message, maxLen = 300)}")
            addCommonContextLines(captured)
        }
        persistReport(
            context = context,
            appSettings = appSettings,
            kind = "transition_error",
            signature = signature,
            payload = buildPayload(
                header = header,
                nowMs = nowMs,
                outcome = "transition_aborted",
                summary = summary,
                recentEvents = captured.recentEvents,
                rawStack = formatStackTrace(error)
            )
        )
    }

    /**
     * Persists a diagnostic report when `MusicViewModel`'s playback watchdog fires because
     * playback made no progress for its timeout window.
     */
    fun recordWatchdogStuck(
        context: Context,
        appSettings: AppSettings,
        mediaId: String?,
        title: String?,
        uri: String?,
        positionMs: Long,
        durationMs: Long,
        playbackState: Int,
        isSeeking: Boolean,
        noProgressDurationMs: Long,
        scenarioMessage: String,
        engine: EngineSnapshot? = null
    ) {
        val nowMs = System.currentTimeMillis()
        recordEvent(
            "watchdog stuck state=${playbackStateName(playbackState)} pos=${formatMs(positionMs)} " +
                "seeking=$isSeeking stalled=${noProgressDurationMs}ms id=$mediaId",
            nowMs
        )
        val safeTitle = sanitizeInline(title, maxLen = 80)
        val header = "=== Playback Watchdog Stuck — $safeTitle ==="
        val signature = "$mediaId|$positionMs|$playbackState|$isSeeking"
        val summary = buildList {
            add("Scenario" to sanitizeInline(scenarioMessage, maxLen = 240))
            add("Track" to "mediaId=${sanitizeInline(mediaId)} | title=$safeTitle | uri=${sanitizeInline(uri, maxLen = 240)}")
            add(
                "Playback" to "state=${playbackStateName(playbackState)} | pos=${formatMs(positionMs)} | " +
                    "dur=${formatMs(durationMs)} | isSeeking=$isSeeking | noProgress=${noProgressDurationMs}ms"
            )
            if (engine != null) {
                add("Format" to engine.formatFormatLine())
                add("Engine" to engine.formatEngineLine())
                add("Pipeline" to engine.formatPipelineLine())
            }
            add("Settings" to formatSettingsLine(appSettings))
            add(
                "Karaoke" to (runCatching { RhythmKaraokeRuntime.peekDiagnosticSummary() }
                    .getOrElse { "error(${it::class.java.simpleName})" })
            )
            add("Outputs" to describeActiveOutputDevices(context))
        }
        persistReport(
            context = context,
            appSettings = appSettings,
            kind = "watchdog_stuck",
            signature = signature,
            payload = buildPayload(
                header = header,
                nowMs = nowMs,
                outcome = "watchdog_paused",
                summary = summary,
                recentEvents = breadcrumbs.snapshot(),
                rawStack = null
            )
        )
    }

    /**
     * Removes the rolling playback diagnostic files from disk asynchronously (called when the user
     * clears logs in Crash Log History).
     */
    fun clearPersistedLogs(context: Context) {
        val dir = File((context.applicationContext ?: context).filesDir, DIAGNOSTICS_DIR)
        ioExecutor.execute {
            clearLogFiles(dir)
        }
    }

    internal fun buildEngineSnapshot(
        floatA: Boolean,
        floatB: Boolean,
        rebuilding: Boolean,
        transitionRunning: Boolean,
        outgoingFinished: Boolean,
        pendingFloatSync: Boolean,
        offloadRequested: Boolean,
        offloadDisabledByFailure: Boolean,
        viperActive: Boolean,
        driftPpm: Double?,
        glitches: Long,
        decoderName: String,
        format: Format?,
        pipeline: AudioPipelineTelemetry
    ): EngineSnapshot = EngineSnapshot(
        floatA = floatA,
        floatB = floatB,
        rebuilding = rebuilding,
        transitionRunning = transitionRunning,
        outgoingFinished = outgoingFinished,
        pendingFloatSync = pendingFloatSync,
        offloadRequested = offloadRequested,
        offloadDisabledByFailure = offloadDisabledByFailure,
        viperActive = viperActive,
        driftPpm = driftPpm,
        glitches = glitches,
        decoderName = decoderName,
        mimeType = format?.sampleMimeType ?: format?.containerMimeType,
        sampleRateHz = format?.sampleRate ?: Format.NO_VALUE,
        channelCount = format?.channelCount ?: Format.NO_VALUE,
        bitrate = format?.bitrate ?: Format.NO_VALUE,
        pcmEncoding = format?.pcmEncoding ?: Format.NO_VALUE,
        pipeline = pipeline
    )

    internal fun formatReport(payload: ReportPayload): String {
        val boundedStack = payload.stackTrace
            ?.trimEnd()
            ?.takeIf { it.isNotEmpty() }
            ?.let { CrashReporter.truncateCrashLog(it, MAX_STACK_TRACE_CHARS) }
        val formattedTime = formatFullTimestamp(payload.timestampMs)
        val raw = buildString {
            appendLine(payload.headerLine)
            appendLine("Time: $formattedTime (${payload.timestampMs})")
            appendLine("App: ${payload.appLine}")
            appendLine("Device: ${payload.deviceLine}")
            appendLine("Outcome: ${payload.outcome}")
            for ((label, value) in payload.summaryLines) {
                appendLine("$label: $value")
            }
            if (payload.recentEvents.isNotEmpty()) {
                appendLine()
                appendLine("--- Recent Playback Events (${payload.recentEvents.size}/$MAX_BREADCRUMBS) ---")
                for (event in payload.recentEvents) {
                    appendLine(event)
                }
            }
            if (boundedStack != null) {
                appendLine()
                appendLine("--- Stack Trace ---")
                appendLine(boundedStack)
            }
        }.trimEnd()
        // Truncate the stack trace first above so the header, state snapshot, and breadcrumb trail
        // stay intact even when a deeply nested exception produces tens of kilobytes of frames.
        return CrashReporter.truncateCrashLog(raw, MAX_REPORT_CHARS)
    }

    internal fun formatStackTrace(throwable: Throwable): String {
        // Use StringWriter/PrintWriter instead of android.util.Log.getStackTraceString so nested
        // UnknownHostException causes are preserved and pure-JVM unit tests work without Robolectric.
        val sw = StringWriter()
        PrintWriter(sw).use { pw -> throwable.printStackTrace(pw) }
        return sw.toString()
    }

    internal fun appendWithRotation(
        dir: File,
        entry: String,
        maxFileBytes: Long = MAX_LOG_FILE_BYTES
    ) {
        synchronized(fileWriteLock) {
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val active = File(dir, LOG_FILE_NAME)
            val backup = File(dir, BACKUP_LOG_FILE_NAME)
            val record = entry + "\n\n"
            val recordBytes = record.toByteArray(Charsets.UTF_8)
            if (active.exists() && active.length() + recordBytes.size > maxFileBytes) {
                if (backup.exists()) {
                    backup.delete()
                }
                if (!active.renameTo(backup)) {
                    // Fall back to overwriting the active file when rename fails (for example on
                    // transient filesystem locks) so disk usage still stays bounded.
                    active.delete()
                }
            }
            active.appendBytes(recordBytes)
        }
    }

    internal fun clearLogFiles(dir: File) {
        synchronized(fileWriteLock) {
            File(dir, LOG_FILE_NAME).delete()
            File(dir, BACKUP_LOG_FILE_NAME).delete()
        }
    }

    internal fun sanitizeInline(value: CharSequence?, maxLen: Int = 160): String {
        if (value == null) return "null"
        val cleaned = value.toString()
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        if (cleaned.isEmpty()) return "\"\""
        return if (cleaned.length <= maxLen) cleaned else cleaned.take(maxLen - 1) + "…"
    }

    fun playbackStateName(state: Int): String = when (state) {
        Player.STATE_IDLE -> "IDLE"
        Player.STATE_BUFFERING -> "BUFFERING"
        Player.STATE_READY -> "READY"
        Player.STATE_ENDED -> "ENDED"
        else -> "STATE($state)"
    }

    fun playWhenReadyReasonName(reason: Int): String = when (reason) {
        Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "FOCUS_LOSS"
        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "NOISY"
        Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
        Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_ITEM"
        Player.PLAY_WHEN_READY_CHANGE_REASON_SUPPRESSED_TOO_LONG -> "SUPPRESSED"
        else -> "REASON($reason)"
    }

    fun transitionReasonName(reason: Int): String = when (reason) {
        Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "REPEAT"
        Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "AUTO"
        Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "SEEK"
        Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED -> "PLAYLIST_CHANGED"
        else -> "REASON($reason)"
    }

    fun discontinuityReasonName(reason: Int): String = when (reason) {
        Player.DISCONTINUITY_REASON_AUTO_TRANSITION -> "AUTO"
        Player.DISCONTINUITY_REASON_SEEK -> "SEEK"
        Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT -> "SEEK_ADJ"
        Player.DISCONTINUITY_REASON_SKIP -> "SKIP"
        Player.DISCONTINUITY_REASON_REMOVE -> "REMOVE"
        Player.DISCONTINUITY_REASON_INTERNAL -> "INTERNAL"
        Player.DISCONTINUITY_REASON_SILENCE_SKIP -> "SILENCE_SKIP"
        else -> "REASON($reason)"
    }

    fun formatSinkDeviceTypes(devices: Array<out AudioDeviceInfo>?): String {
        if (devices.isNullOrEmpty()) return "[]"
        val names = devices
            .asSequence()
            .filter { it.isSink }
            .map { audioDeviceTypeName(it.type) }
            .distinct()
            .toList()
        return if (names.isEmpty()) "[]" else names.joinToString(prefix = "[", postfix = "]")
    }

    private fun MutableList<Pair<String, String>>.addCommonContextLines(captured: CapturedContext) {
        add("Track" to captured.currentTrack.formatLine())
        if (captured.failingTrack != null) {
            add("FailingTrack" to captured.failingTrack.formatLine())
        }
        add("Playback" to captured.playbackLine)
        captured.engine?.let { engine ->
            add("Format" to engine.formatFormatLine())
            add("Engine" to engine.formatEngineLine())
            add("Pipeline" to engine.formatPipelineLine())
        }
        add("Settings" to captured.settingsLine)
        add("Karaoke" to captured.karaokeLine)
        add("Outputs" to captured.outputsLine)
    }

    private fun buildPayload(
        header: String,
        nowMs: Long,
        outcome: String,
        summary: List<Pair<String, String>>,
        recentEvents: List<String>,
        rawStack: String?
    ): ReportPayload = ReportPayload(
        headerLine = header,
        timestampMs = nowMs,
        appLine = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | pid=${Process.myPid()} | debug=${BuildConfig.DEBUG}",
        deviceLine = "${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        outcome = outcome,
        summaryLines = summary,
        recentEvents = recentEvents,
        stackTrace = rawStack
    )

    private fun persistReport(
        context: Context,
        appSettings: AppSettings,
        kind: String,
        signature: String,
        payload: ReportPayload
    ) {
        val suppressedCount = duplicateGate.checkAndRecord("$kind|$signature", payload.timestampMs)
        if (suppressedCount < 0) return

        val finalPayload = if (suppressedCount > 0) {
            payload.copy(outcome = "${payload.outcome} (suppressed $suppressedCount recent dup)")
        } else {
            payload
        }
        val report = formatReport(finalPayload)
        val appContext = context.applicationContext ?: context
        val dir = File(appContext.filesDir, DIAGNOSTICS_DIR)
        try {
            appSettings.addCrashLogEntryWithTimestamp(payload.timestampMs, report)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to record playback diagnostic entry in crash log history", t)
        }
        try {
            ioExecutor.execute {
                try {
                    appendWithRotation(dir, report)
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to append playback diagnostic entry to rolling log file", t)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to schedule playback diagnostic file write", t)
        }
    }

    private fun snapshotTrack(index: Int, count: Int, item: MediaItem?): TrackSnapshot = TrackSnapshot(
        index = index,
        count = count,
        mediaId = item?.mediaId,
        title = item?.mediaMetadata?.title?.toString(),
        artist = item?.mediaMetadata?.artist?.toString(),
        uri = item?.localConfiguration?.uri?.toString()
    )

    private fun formatSettingsLine(appSettings: AppSettings): String =
        "offloadRaw=${appSettings.audioOffloadEnabled.value} | " +
            "offloadActive=${appSettings.isAudioOffloadActive.value} | " +
            "offloadLiteEnforced=${appSettings.isOffloadEnforcedByLiteMode.value} | " +
            "routingRaw=${appSettings.audioRoutingMode.value} | " +
            "routingEff=${appSettings.effectiveAudioRoutingMode.value} | " +
            "karaokeEnabled=${appSettings.isKaraokeEnabled.value} | " +
            "karaokeHolding=${appSettings.isKaraokeSessionHoldingAudio.value} | " +
            "crossfade=${appSettings.crossfade.value}(${String.format(Locale.US, "%.1fs", appSettings.crossfadeDuration.value)}) | " +
            "skipSilence=${appSettings.skipSilenceEnabled.value} | " +
            "floatPref=${appSettings.audioEngineFloatOutput.value} | " +
            "eq=${appSettings.equalizerEnabled.value} | " +
            "replayGain=${appSettings.replayGain.value} | " +
            "bass=${appSettings.bassBoostEnabled.value} | " +
            "virt=${appSettings.virtualizerEnabled.value} | " +
            "mono=${appSettings.monoAudioEnabled.value} | " +
            "decoderExt=${appSettings.decoderExtensionsEnabled.value} | " +
            "gapless=${appSettings.gaplessPlayback.value} | " +
            "batterySaver=${appSettings.batterySaverEnabled.value}"

    private fun describeActiveOutputDevices(context: Context): String {
        return try {
            val am = (context.applicationContext ?: context)
                .getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return "unavailable"
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val names = devices.map { audioDeviceTypeName(it.type) }.distinct()
            if (names.isEmpty()) "none" else names.joinToString(", ")
        } catch (t: Throwable) {
            "error(${t::class.java.simpleName})"
        }
    }

    @Suppress("InlinedApi")
    private fun audioDeviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "EARPIECE"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> "LINE_DIGITAL"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI_EARC"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB_ACCESSORY"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_DOCK -> "DOCK"
        AudioDeviceInfo.TYPE_HEARING_AID -> "HEARING_AID"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE_SPEAKER"
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> "BLE_BROADCAST"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        else -> "TYPE($type)"
    }

    private fun repeatModeName(mode: Int): String = when (mode) {
        Player.REPEAT_MODE_OFF -> "OFF"
        Player.REPEAT_MODE_ONE -> "ONE"
        Player.REPEAT_MODE_ALL -> "ALL"
        else -> "MODE($mode)"
    }

    @OptIn(UnstableApi::class)
    private fun exoErrorTypeName(type: Int): String = when (type) {
        ExoPlaybackException.TYPE_SOURCE -> "SOURCE"
        ExoPlaybackException.TYPE_RENDERER -> "RENDERER"
        ExoPlaybackException.TYPE_UNEXPECTED -> "UNEXPECTED"
        ExoPlaybackException.TYPE_REMOTE -> "REMOTE"
        else -> "UNKNOWN"
    }

    @OptIn(UnstableApi::class)
    private fun formatCompactMedia3Format(format: Format): String =
        "${sanitizeInline(format.sampleMimeType)}/${format.sampleRate}Hz/${format.channelCount}ch/enc=${encodingName(format.pcmEncoding)}"

    @OptIn(UnstableApi::class)
    private fun encodingName(encoding: Int): String = when (encoding) {
        C.ENCODING_INVALID -> "INVALID"
        C.ENCODING_PCM_8BIT -> "PCM_8"
        C.ENCODING_PCM_16BIT -> "PCM_16"
        C.ENCODING_PCM_16BIT_BIG_ENDIAN -> "PCM_16_BE"
        C.ENCODING_PCM_24BIT -> "PCM_24"
        C.ENCODING_PCM_24BIT_BIG_ENDIAN -> "PCM_24_BE"
        C.ENCODING_PCM_32BIT -> "PCM_32"
        C.ENCODING_PCM_32BIT_BIG_ENDIAN -> "PCM_32_BE"
        C.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        Format.NO_VALUE -> "NO_VALUE"
        else -> "ENC"
    }

    private fun formatMs(ms: Long): String = if (ms == C.TIME_UNSET) "UNSET" else "${ms}ms"

    private fun rootCauseOf(throwable: Throwable): Throwable {
        var current = throwable
        var depth = 0
        while (current.cause != null && current.cause !== current && depth < 16) {
            current = current.cause!!
            depth++
        }
        return current
    }

    private val fullDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)

    private fun formatFullTimestamp(nowMs: Long): String = synchronized(fullDateFormat) {
        fullDateFormat.format(Date(nowMs))
    }

    private inline fun <T> safeRead(fallback: T, block: () -> T): T = try {
        block()
    } catch (_: Throwable) {
        fallback
    }
}

/**
 * Thread-safe bounded ring buffer for timestamped playback breadcrumbs, with optional per-key
 * deduplication so polling updates never evict meaningful lifecycle transitions.
 */
internal class PlaybackBreadcrumbBuffer(
    private val capacity: Int
) {
    private val entries = ArrayDeque<String>(capacity)
    private val lastByKey = HashMap<String, String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    init {
        require(capacity > 0) { "capacity must be positive, got $capacity" }
    }

    @Synchronized
    fun record(message: String, nowMs: Long) {
        if (entries.size == capacity) {
            entries.removeFirst()
        }
        entries.addLast("${timeFormat.format(Date(nowMs))} $message")
    }

    @Synchronized
    fun recordIfChanged(key: String, value: String, message: String, nowMs: Long): Boolean {
        if (lastByKey[key] == value) return false
        lastByKey[key] = value
        record(message, nowMs)
        return true
    }

    @Synchronized
    fun snapshot(): List<String> = entries.toList()
}

/**
 * Suppresses consecutive identical diagnostic reports arriving within [windowMs] so a tight
 * playback error loop cannot evict unrelated entries from the 12-slot crash log history.
 */
internal class DuplicateReportGate(
    private val windowMs: Long
) {
    private var lastSignature: String? = null
    private var lastRecordedAtMs: Long = Long.MIN_VALUE
    private var suppressedSinceLast: Int = 0

    /**
     * Returns `-1` when [signature] should be suppressed as a recent duplicate of the preceding
     * report; otherwise returns the count of prior suppressed duplicates (`>= 0`) and records this
     * emission.
     */
    @Synchronized
    fun checkAndRecord(signature: String, nowMs: Long): Int {
        val elapsed = nowMs - lastRecordedAtMs
        if (signature == lastSignature && elapsed in 0L until windowMs) {
            suppressedSinceLast++
            return -1
        }
        val priorSuppressed = suppressedSinceLast
        lastSignature = signature
        lastRecordedAtMs = nowMs
        suppressedSinceLast = 0
        return priorSuppressed
    }
}
