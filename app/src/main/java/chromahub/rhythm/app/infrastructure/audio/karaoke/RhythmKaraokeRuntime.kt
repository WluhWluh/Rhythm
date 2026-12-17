/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio.karaoke

import android.content.Context
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import chromahub.rhythm.app.core.domain.audio.KaraokeBannerEvent
import chromahub.rhythm.app.core.domain.audio.KaraokeBannerNotifier
import chromahub.rhythm.app.core.domain.audio.KaraokeController
import chromahub.rhythm.app.core.domain.audio.KaraokeLocalModelState
import chromahub.rhythm.app.core.domain.audio.KaraokeModelSpec
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferFailureReason
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferSource
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferState
import chromahub.rhythm.app.core.domain.audio.KaraokeSessionPhase
import chromahub.rhythm.app.core.domain.audio.KaraokeUiState
import chromahub.rhythm.app.core.domain.audio.KaraokeUnsupportedReason
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.diagnostics.PlaybackDiagnosticsLog
import io.github.wluhwluh.separation.core.model.CausalBand5ModelContract
import io.github.wluhwluh.separation.core.model.HashMatchStatus
import io.github.wluhwluh.separation.core.model.LocalModelState
import io.github.wluhwluh.separation.core.model.ModelTransferFailureReason
import io.github.wluhwluh.separation.core.model.ModelTransferSource
import io.github.wluhwluh.separation.core.model.ModelTransferState
import io.github.wluhwluh.separation.core.model.PinnedReleaseModelSpec
import io.github.wluhwluh.separation.core.model.SessionCreationFailureReason
import io.github.wluhwluh.separation.media3.Media3SourceSeparation
import io.github.wluhwluh.separation.media3.Media3SourceSeparationConfig
import io.github.wluhwluh.separation.media3.model.SeparationExternalBlockReason
import io.github.wluhwluh.separation.media3.model.SeparationPlaybackEvent
import io.github.wluhwluh.separation.media3.model.SeparationSessionPhase
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason
import io.github.wluhwluh.separation.media3.model.SourceSeparationState
import io.github.wluhwluh.separation.media3.playback.DefaultPassthroughFallbackProbe
import io.github.wluhwluh.separation.media3.playback.PassthroughFallbackProbe
import io.github.wluhwluh.separation.media3.playback.PlaybackSeparationSnapshot
import io.github.wluhwluh.separation.media3.playback.SourceSeparationController
import io.github.wluhwluh.separation.media3.playback.SourceSeparationPlaybackHooks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Process-wide owner of the `media3-causal-separation` facade and its Rhythm controller adapter.
 *
 * Why a process-wide singleton instead of scoping to `MediaPlaybackService`:
 * 1. `Media3SourceSeparation` wraps an AndroidX Preferences DataStore, which throws if multiple
 *    instances open the same file across service restarts in one process.
 * 2. Users must be able to inspect, download, or import the Karaoke model from settings even
 *    before `MediaPlaybackService` starts or after it is destroyed.
 *
 * Playback resources (native session, worker thread, grace timer, and `AudioDeviceCallback`) are
 * still released explicitly in [onPlaybackServiceDestroyed] while keeping the model repository and
 * DataStore instance alive.
 */
@OptIn(UnstableApi::class)
class RhythmKaraokeRuntime private constructor(
    private val separation: Media3SourceSeparation,
    private val controller: RhythmKaraokeController
) {
    companion object {
        private const val TAG = "RhythmKaraokeRuntime"
        private val lock = Any()

        @Volatile
        private var instance: RhythmKaraokeRuntime? = null

        fun getController(context: Context): KaraokeController =
            getOrCreate(context).controller

        fun getPlaybackHooks(context: Context): SourceSeparationPlaybackHooks =
            getOrCreate(context).separation.playbackHooks

        /**
         * Returns a one-line diagnostic summary without lazily initializing the runtime or its
         * underlying DataStore if Karaoke has never been touched in this process.
         */
        fun peekDiagnosticSummary(): String {
            val current = instance ?: return "uninitialized"
            val snap = current.separation.coordinator.snapshot.value
            val ui = current.controller.state.value
            val model = when (val m = ui.localModelState) {
                KaraokeLocalModelState.Missing -> "Missing"
                is KaraokeLocalModelState.Present ->
                    "Present(${if (m.matchesPinnedHash) "pinned" else "custom"}, ${m.byteSize}B)"
            }
            val blend = String.format(java.util.Locale.US, "%.2f/%.2f", snap.savedBlend, snap.liveBlend)
            return "enabled=${snap.userEnabled} | phase=${snap.sessionPhase} | " +
                "playing=${snap.isPlaying} | offloadBlocked=${snap.isAudioOffloadBlocked} | " +
                "blend=$blend | load=${snap.performanceLoadPercent ?: -1}% | " +
                "unsupported=${snap.unsupportedReason} | extBlocks=${snap.externalBlockReasons} | " +
                "model=$model"
        }

        /**
         * Tears down active playback bindings, the shared worker thread, the native inference
         * session, and the route callback when `MediaPlaybackService` is destroyed, without
         * closing the underlying DataStore or cancelling an in-flight model download.
         */
        fun onPlaybackServiceDestroyed() {
            val current = instance ?: return
            current.controller.runWithForceDisableGuard {
                current.separation.playbackHooks.release()
            }
        }

        private fun getOrCreate(context: Context): RhythmKaraokeRuntime {
            instance?.let { return it }
            return synchronized(lock) {
                instance ?: create(context.applicationContext).also { created ->
                    instance = created
                }
            }
        }

        private fun create(appContext: Context): RhythmKaraokeRuntime {
            val appSettings = AppSettings.getInstance(appContext)
            // Why specify pinnedModelSpec here: media3-causal-separation intentionally ships no
            // default model URL or digest so the host explicitly controls release provenance.
            val pinnedModelSpec = PinnedReleaseModelSpec(
                modelId = KaraokeModelSpec.MODEL_ID,
                contractId = CausalBand5ModelContract.CONTRACT_ID,
                releaseTag = KaraokeModelSpec.RELEASE_TAG,
                assetFileName = KaraokeModelSpec.ASSET_FILE_NAME,
                primaryUrl = KaraokeModelSpec.PRIMARY_URL,
                expectedByteSize = KaraokeModelSpec.EXPECTED_BYTE_SIZE,
                expectedSha256 = KaraokeModelSpec.EXPECTED_SHA256
            )
            val separation = Media3SourceSeparation.create(
                context = appContext,
                config = Media3SourceSeparationConfig(
                    pinnedModelSpec = pinnedModelSpec,
                    passthroughFallbackProbe = RhythmPassthroughFallbackProbe(
                        isDecoderExtensionsEnabled = { appSettings.decoderExtensionsEnabled.value }
                    )
                )
            )
            val controller = RhythmKaraokeController(
                delegate = separation.controller,
                snapshotFlow = separation.coordinator.snapshot,
                playbackEvents = separation.playbackHooks.playbackEvents,
                onExclusivityChanged = appSettings::updateKaraokeSessionState,
                onBannerEvent = KaraokeBannerNotifier::post,
                onUnhandledExternalBlock = { reason ->
                    Log.w(TAG, "Ignoring unexpected external separation block: $reason")
                },
                onDiagnosticStateChanged = { signature, message ->
                    PlaybackDiagnosticsLog.recordEventIfChanged("karaoke", signature, message)
                },
                onDiagnosticEvent = PlaybackDiagnosticsLog::recordEvent
            )
            // Register immediately so preemption works even if MediaPlaybackService starts before
            // MainActivity (for example via Bluetooth auto-resume or a home-screen widget).
            appSettings.setKaraokeForceDisableHandler(controller::forceDisableNow)
            return RhythmKaraokeRuntime(
                separation = separation,
                controller = controller
            )
        }
    }
}

/**
 * Selects between FFmpeg-aware and MediaCodec-only passthrough fallback probes based on Rhythm's
 * decoder-extension toggle.
 *
 * Why two cached probes instead of one: [DefaultPassthroughFallbackProbe] memoizes MIME verdicts
 * for its lifetime. Separating the two modes prevents stale cache entries from blocking compressed
 * passthrough when decoder extensions are disabled (or overlooking FFmpeg after enabling them).
 */
@OptIn(UnstableApi::class)
private class RhythmPassthroughFallbackProbe(
    private val isDecoderExtensionsEnabled: () -> Boolean
) : PassthroughFallbackProbe {
    private val withFfmpeg = DefaultPassthroughFallbackProbe(useReflectiveFfmpegFallback = true)
    private val withoutFfmpeg = DefaultPassthroughFallbackProbe(useReflectiveFfmpegFallback = false)

    override fun hasLocalPcmDecoder(sampleMimeType: String?): Boolean {
        val probe = if (isDecoderExtensionsEnabled()) withFfmpeg else withoutFfmpeg
        return probe.hasLocalPcmDecoder(sampleMimeType)
    }
}

/**
 * Filters transient occupancy snapshots around immediate preemption (`forceDisableNow`).
 *
 * Why this exists: [AppSettings] clears its in-memory Karaoke occupancy synchronously when the
 * user turns on Audio Offload or Bit-Perfect, whereas `SourceSeparationAudioSink` keeps reporting
 * `isAudioOffloadBlocked = true` until ExoPlayer's playback thread consumes
 * `ControlCommand.ForceDisable` on the next audio callback. Forwarding that brief stale
 * `(userEnabled = false, isAudioOffloadBlocked = true)` snapshot would flip occupancy back to
 * `true` and emit a spurious "paused" banner right after the preemption banner.
 */
internal class KaraokeExclusivitySyncGuard {
    private var forceDisableInFlight: Int = 0
    private var suppressStaleHoldingUntilReleased: Boolean = false

    fun onBeginForceDisable() {
        forceDisableInFlight += 1
        suppressStaleHoldingUntilReleased = true
    }

    fun onEndForceDisable() {
        forceDisableInFlight = (forceDisableInFlight - 1).coerceAtLeast(0)
    }

    fun onEnableRequested() {
        // Leave suppression armed if a concurrent forceDisableNow() is still inside the
        // coordinator; if enable wins ordering, resolve(userEnabled = true, ...) clears it.
        if (forceDisableInFlight == 0) {
            suppressStaleHoldingUntilReleased = false
        }
    }

    /**
     * Resolves `(enabled, holdingAudio)` for [AppSettings], or returns `null` while an immediate
     * disable call is still executing and the snapshot may predate it.
     */
    fun resolve(userEnabled: Boolean, isAudioOffloadBlocked: Boolean): Pair<Boolean, Boolean>? {
        if (forceDisableInFlight > 0) return null
        if (userEnabled) {
            suppressStaleHoldingUntilReleased = false
            return true to isAudioOffloadBlocked
        }
        if (!isAudioOffloadBlocked) {
            suppressStaleHoldingUntilReleased = false
            return false to false
        }
        return if (suppressStaleHoldingUntilReleased) {
            false to false
        } else {
            false to true
        }
    }
}

/**
 * Adapts `:separation-media3`'s headless [SourceSeparationController] to Rhythm's decoupled
 * [KaraokeController], mirrors session occupancy into [AppSettings], and routes transient playback
 * events into Rhythm's top floating banner bus.
 *
 * Note: Rhythm does not call `hooks.setExternalBlock(BIT_PERFECT, ...)` because Rhythm's policy is
 * for Karaoke to temporarily override Bit-Perfect and Audio Offload while active/in-grace, and for
 * explicit user activation of those controls to preempt Karaoke via [forceDisableNow].
 */
internal class RhythmKaraokeController(
    private val delegate: SourceSeparationController,
    private val snapshotFlow: StateFlow<PlaybackSeparationSnapshot>,
    private val playbackEvents: SharedFlow<SeparationPlaybackEvent>,
    private val onExclusivityChanged: (enabled: Boolean, holdingAudio: Boolean) -> Unit,
    private val onBannerEvent: (KaraokeBannerEvent) -> Unit,
    private val onUnhandledExternalBlock: (SeparationExternalBlockReason) -> Unit = {},
    private val onDiagnosticStateChanged: (signature: String, message: String) -> Unit = { _, _ -> },
    private val onDiagnosticEvent: (String) -> Unit = {},
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : KaraokeController {

    private val exclusivitySyncLock = Any()
    private val syncGuard = KaraokeExclusivitySyncGuard()

    override val state: StateFlow<KaraokeUiState> = delegate.state
        .map(::toKaraokeUiState)
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = toKaraokeUiState(delegate.state.value)
        )

    init {
        scope.launch {
            snapshotFlow.collect { snap ->
                syncExclusivityFromLatest()
                // Track only coarse phase/exclusivity transitions so load% polling and slider
                // drags do not evict earlier playback events from the breadcrumb buffer.
                val sig = "${snap.userEnabled}|${snap.sessionPhase}|${snap.isAudioOffloadBlocked}|" +
                    "${snap.unsupportedReason}|${snap.externalBlockReasons}"
                onDiagnosticStateChanged(
                    sig,
                    "karaoke enabled=${snap.userEnabled} phase=${snap.sessionPhase} " +
                        "offloadBlocked=${snap.isAudioOffloadBlocked} unsupported=${snap.unsupportedReason} " +
                        "extBlocks=${snap.externalBlockReasons}"
                )
            }
        }
        scope.launch {
            playbackEvents.collect { event ->
                onDiagnosticEvent("karaoke event=$event")
                val banner = toKaraokeBannerEvent(event)
                if (banner != null) {
                    onBannerEvent(banner)
                } else if (event is SeparationPlaybackEvent.ExternalRouteBlocked) {
                    onUnhandledExternalBlock(event.reason)
                }
            }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        if (enabled) {
            synchronized(exclusivitySyncLock) {
                syncGuard.onEnableRequested()
            }
        }
        delegate.setEnabled(enabled)
        // Why sync synchronously: AppSettings should pause Bit-Perfect routing and Audio Offload
        // immediately on the caller thread instead of waiting for an async StateFlow wakeup.
        syncExclusivityFromLatest()
    }

    override fun previewBlend(blend: Float) = delegate.previewBlend(blend)

    override fun commitBlend(blend: Float) = delegate.commitBlend(blend)

    override fun resetBlend() = delegate.resetBlend()

    override fun forceDisableNow() {
        runWithForceDisableGuard(delegate::forceDisableNow)
    }

    override fun refreshModelState() = delegate.refreshModelState()

    override fun downloadOfficialModel() = delegate.downloadOfficialModel()

    override fun downloadModelFromUrl(url: String) = delegate.downloadModelFromUrl(url)

    override fun importLocalModel(uriString: String) {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return
        delegate.importLocalModel(trimmed.toUri())
    }

    override fun cancelModelTransfer() = delegate.cancelModelTransfer()

    override fun deleteModel() {
        // RealSourceSeparationController.deleteModel() immediately disables any running session;
        // guard it the same way as forceDisableNow() so stale offload-block snapshots stay muted.
        runWithForceDisableGuard(delegate::deleteModel)
    }

    internal fun runWithForceDisableGuard(action: () -> Unit) {
        synchronized(exclusivitySyncLock) {
            syncGuard.onBeginForceDisable()
        }
        try {
            action()
        } finally {
            synchronized(exclusivitySyncLock) {
                syncGuard.onEndForceDisable()
                syncExclusivityFromLatestLocked()
            }
        }
    }

    private fun syncExclusivityFromLatest() {
        synchronized(exclusivitySyncLock) {
            syncExclusivityFromLatestLocked()
        }
    }

    private fun syncExclusivityFromLatestLocked() {
        // Why read snapshotFlow.value under the lock instead of passing the collected emission:
        // prevents a delayed coroutine wakeup from replaying an older snapshot after a newer
        // forceDisableNow() or setEnabled() already updated the coordinator.
        val latest = snapshotFlow.value
        val resolved = syncGuard.resolve(
            userEnabled = latest.userEnabled,
            isAudioOffloadBlocked = latest.isAudioOffloadBlocked
        ) ?: return
        onExclusivityChanged(resolved.first, resolved.second)
    }
}

internal fun toKaraokeUiState(state: SourceSeparationState): KaraokeUiState = KaraokeUiState(
    enabled = state.enabled,
    isPlaying = state.isPlaying,
    sessionPhase = when (state.sessionPhase) {
        SeparationSessionPhase.IDLE -> KaraokeSessionPhase.IDLE
        SeparationSessionPhase.LOADING_MODEL -> KaraokeSessionPhase.LOADING_MODEL
        SeparationSessionPhase.PREFILLING -> KaraokeSessionPhase.PREFILLING
        SeparationSessionPhase.RUNNING_WET -> KaraokeSessionPhase.RUNNING_WET
        SeparationSessionPhase.GRACE_UNITY -> KaraokeSessionPhase.GRACE_UNITY
        SeparationSessionPhase.BYPASS_UNSUPPORTED -> KaraokeSessionPhase.BYPASS_UNSUPPORTED
        SeparationSessionPhase.DEGRADED -> KaraokeSessionPhase.DEGRADED
    },
    unsupportedReason = when (state.unsupportedReason) {
        null -> null
        SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED ->
            KaraokeUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED
        SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK ->
            KaraokeUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK
        SeparationUnsupportedReason.OPUS_AMBISONICS ->
            KaraokeUnsupportedReason.OPUS_AMBISONICS
    },
    performanceLoadPercent = state.performanceLoadPercent,
    savedBlend = state.savedBlend,
    liveBlend = state.liveBlend,
    localModelState = when (val model = state.localModelState) {
        LocalModelState.Missing -> KaraokeLocalModelState.Missing
        is LocalModelState.Present -> KaraokeLocalModelState.Present(
            byteSize = model.byteSize,
            sha256 = model.sha256,
            matchesPinnedHash = model.hashMatchStatus != HashMatchStatus.MISMATCH_WITH_PINNED
        )
    },
    transferState = when (val transfer = state.transferState) {
        ModelTransferState.Idle -> KaraokeModelTransferState.Idle
        is ModelTransferState.Transferring -> KaraokeModelTransferState.Transferring(
            source = toKaraokeTransferSource(transfer.source),
            downloadedBytes = transfer.downloadedBytes,
            totalBytes = transfer.totalBytes,
            usingMirror = transfer.usingMirror
        )
        is ModelTransferState.LastTransferFailed -> KaraokeModelTransferState.LastTransferFailed(
            source = toKaraokeTransferSource(transfer.source),
            reason = toKaraokeTransferFailureReason(transfer.reason),
            httpStatusCode = transfer.httpStatusCode
        )
    },
    isHydrating = state.isHydrating
)

private fun toKaraokeTransferSource(source: ModelTransferSource): KaraokeModelTransferSource =
    when (source) {
        ModelTransferSource.OFFICIAL -> KaraokeModelTransferSource.OFFICIAL
        ModelTransferSource.CUSTOM_URL -> KaraokeModelTransferSource.CUSTOM_URL
        ModelTransferSource.LOCAL_URI -> KaraokeModelTransferSource.LOCAL_URI
    }

private fun toKaraokeTransferFailureReason(
    reason: ModelTransferFailureReason
): KaraokeModelTransferFailureReason = when (reason) {
    ModelTransferFailureReason.INVALID_URL -> KaraokeModelTransferFailureReason.INVALID_URL
    ModelTransferFailureReason.HTTPS_REQUIRED -> KaraokeModelTransferFailureReason.HTTPS_REQUIRED
    ModelTransferFailureReason.HTTP_ERROR -> KaraokeModelTransferFailureReason.HTTP_ERROR
    ModelTransferFailureReason.FILE_TOO_LARGE -> KaraokeModelTransferFailureReason.FILE_TOO_LARGE
    ModelTransferFailureReason.EMPTY_FILE -> KaraokeModelTransferFailureReason.EMPTY_FILE
    ModelTransferFailureReason.HTML_ERROR_PAGE -> KaraokeModelTransferFailureReason.HTML_ERROR_PAGE
    ModelTransferFailureReason.INCOMPLETE_DOWNLOAD ->
        KaraokeModelTransferFailureReason.INCOMPLETE_DOWNLOAD
    ModelTransferFailureReason.CHECKSUM_MISMATCH ->
        KaraokeModelTransferFailureReason.CHECKSUM_MISMATCH
    ModelTransferFailureReason.UNABLE_TO_OPEN_FILE ->
        KaraokeModelTransferFailureReason.UNABLE_TO_OPEN_FILE
    ModelTransferFailureReason.OFFICIAL_SPEC_UNCONFIGURED ->
        KaraokeModelTransferFailureReason.OFFICIAL_SPEC_UNCONFIGURED
    ModelTransferFailureReason.TRANSFER_FAILED -> KaraokeModelTransferFailureReason.TRANSFER_FAILED
}

internal fun toKaraokeBannerEvent(event: SeparationPlaybackEvent): KaraokeBannerEvent? =
    when (event) {
        is SeparationPlaybackEvent.UnsupportedTrackBypassed -> when (event.reason) {
            SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED ->
                KaraokeBannerEvent.UnsupportedFormat
            SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK ->
                KaraokeBannerEvent.UnsupportedPassthrough
            SeparationUnsupportedReason.OPUS_AMBISONICS ->
                KaraokeBannerEvent.UnsupportedAmbisonics
        }
        is SeparationPlaybackEvent.OverloadAutoDisabled -> KaraokeBannerEvent.OverloadDisabled
        is SeparationPlaybackEvent.SessionInitFailed -> when (event.reason) {
            SessionCreationFailureReason.MODEL_FILE_MISSING -> KaraokeBannerEvent.ModelMissing
            SessionCreationFailureReason.INVALID_TFLITE_FORMAT,
            SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH -> KaraokeBannerEvent.ModelInvalid
            SessionCreationFailureReason.RUNTIME_UNAVAILABLE ->
                KaraokeBannerEvent.RuntimeUnavailable
            SessionCreationFailureReason.SESSION_INIT_FAILED -> KaraokeBannerEvent.InitFailed
        }
        is SeparationPlaybackEvent.RuntimeFaultDisabled -> KaraokeBannerEvent.RuntimeFault
        is SeparationPlaybackEvent.ExternalRouteBlocked -> when (event.reason) {
            SeparationExternalBlockReason.BIT_PERFECT -> KaraokeBannerEvent.PreemptedByBitPerfect
            SeparationExternalBlockReason.HOST_POLICY -> KaraokeBannerEvent.PreemptedByLiteModeOffload
            // Rhythm does not implement a remote Cast playback player and never calls setExternalBlock.
            SeparationExternalBlockReason.REMOTE_OUTPUT -> null
        }
    }
