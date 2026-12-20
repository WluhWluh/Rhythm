/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import chromahub.rhythm.app.core.device.HiFiCapabilityChecker
import chromahub.rhythm.app.core.device.DeviceCapabilitiesProvider
import androidx.media3.exoplayer.DecoderReuseEvaluation
import java.util.concurrent.TimeUnit
import android.os.Build
import androidx.media3.common.TrackSelectionParameters
import chromahub.rhythm.app.shared.data.model.AppSettings
import android.net.Uri
import chromahub.rhythm.app.infrastructure.audio.RhythmBassBoostProcessor
import chromahub.rhythm.app.infrastructure.audio.RhythmSpatializationProcessor
import chromahub.rhythm.app.infrastructure.audio.RhythmMonoAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.StreamHealthTracker
import chromahub.rhythm.app.infrastructure.audio.dsp.AudioPipelineTelemetry
import chromahub.rhythm.app.infrastructure.audio.dsp.RhythmAudioSinkCoordinator
import chromahub.rhythm.app.infrastructure.audio.dsp.SampleRateCapAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.dsp.SurroundDownmixAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.haptics.MusicHapticsController
import chromahub.rhythm.app.infrastructure.audio.haptics.MusicHapticsTapProcessor
import chromahub.rhythm.app.infrastructure.audio.peq.RhythmParametricEqAudioProcessor
import chromahub.rhythm.app.infrastructure.audio.usb.BitPerfectUsbAudioOutputProvider
import chromahub.rhythm.app.infrastructure.audio.usb.PostAmpAudioOutputProvider
import chromahub.rhythm.app.infrastructure.audio.usb.UsbBitPerfectPolicy
import chromahub.rhythm.app.infrastructure.service.player.automix.DeckEqAudioProcessor
import chromahub.rhythm.app.shared.data.model.TransitionSettings
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainAudioProcessor
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainCache
import chromahub.rhythm.app.infrastructure.service.player.replaygain.ReplayGainUtil
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import io.github.wluhwluh.separation.core.diagnostics.SeparationDiagnostics
import io.github.wluhwluh.separation.media3.playback.SeparationPlaybackBinding
import io.github.wluhwluh.separation.media3.playback.SourceSeparationPlaybackHooks
import chromahub.rhythm.app.util.calculateVolumeIn
import chromahub.rhythm.app.util.calculateVolumeOut
import chromahub.rhythm.app.util.envelope
import chromahub.rhythm.app.util.diagnostics.PlaybackDiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.core.net.toUri

/**
 * Manages two ExoPlayer instances (A and B) to enable seamless crossfade transitions.
 *
 * Player A is the designated "master" player, which is exposed to the MediaSession.
 * Player B is the auxiliary player used to pre-buffer and fade in the next track.
 * After a transition, the players swap roles — Player A adopts the state of Player B,
 * ensuring continuity for the MediaSession.
 */
@OptIn(UnstableApi::class)
class RhythmPlayerEngine(
    context: Context,
    private val bassBoostProcessor: RhythmBassBoostProcessor? = null,
    private val spatializationProcessor: RhythmSpatializationProcessor? = null,
    private val monoProcessor: RhythmMonoAudioProcessor? = null,
    private val viperProcessor: chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor? = null,
    private val parametricEqProcessor: RhythmParametricEqAudioProcessor? = null,
    private val hapticsController: MusicHapticsController? = null,
    private val preloadController: PreloadController? = null,
    private val separationHooks: SourceSeparationPlaybackHooks? = null
) {
    private val appContext: Context = context.applicationContext ?: context
    companion object {
        private const val TAG = "RhythmPlayerEngine"
        private const val PREF_OFFLOAD_FAILED_FINGERPRINT = "offload_failed_build_fingerprint"

        /**
         * Mirrors [updatePlaybackParameters] clamping so float-output rebuild checks match the
         * effective speed/pitch applied to ExoPlayer.
         */
        internal fun isPlaybackRateModified(speed: Float, pitch: Float): Boolean {
            val clampedSpeed = speed.coerceIn(0.25f, 3.0f)
            val clampedPitch = pitch.coerceIn(0.5f, 2.0f)
            return kotlin.math.abs(clampedSpeed - 1f) > 0.001f ||
                kotlin.math.abs(clampedPitch - 1f) > 0.001f
        }

        /**
         * Mirrors [performOverlapTransition]'s 0.002..0.06 Automix tempo-sync band so the standby
         * deck can be rebuilt to 16-bit PCM before overlap when tempo matching will engage.
         */
        internal fun requiresTempoSync(settings: TransitionSettings): Boolean {
            return !settings.isManualSkip &&
                kotlin.math.abs(settings.tempoRatio - 1.0f) in 0.002f..0.06f
        }

        /**
         * Returns whether a deck configured with [configuredFloatOutput] must be rebuilt so Media3
         * `DefaultAudioSink` does not bypass `AudioProcessorChain` (`SonicAudioProcessor` and
         * silence skipping) on 24/32-bit PCM when [requires16BitOnly] flips at runtime, or to
         * restore float output once the user returns to 1.0x/1.0x without silence skipping.
         */
        internal fun shouldRebuildForFloatOutputChange(
            configuredFloatOutput: Boolean,
            floatSettingEnabled: Boolean,
            hiFiSupported: Boolean,
            isBitPerfectRouting: Boolean,
            requires16BitOnly: Boolean
        ): Boolean {
            if (isBitPerfectRouting) return false
            val desiredFloatOutput = UsbBitPerfectPolicy.resolveEffectiveFloatOutputForEngine(
                floatSettingEnabled = floatSettingEnabled,
                hiFiSupported = hiFiSupported,
                isBitPerfectRouting = false,
                requires16BitOnly = requires16BitOnly
            )
            if (configuredFloatOutput == desiredFloatOutput) return false
            // Always tear down a float sink when 16-bit processing is required, including when the
            // float sink originated from an earlier Bit-Perfect routing session.
            if (configuredFloatOutput && requires16BitOnly) return true
            // Restore float output only when the user explicitly opted into float output.
            return !configuredFloatOutput && desiredFloatOutput && floatSettingEnabled
        }
    }

    private data class DeckProcessors(
        val bass: RhythmBassBoostProcessor?,
        val spatial: RhythmSpatializationProcessor?,
        val mono: RhythmMonoAudioProcessor?,
        val viper: chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor?,
        val peq: RhythmParametricEqAudioProcessor?,
        val downmix: SurroundDownmixAudioProcessor,
        val rateCap: SampleRateCapAudioProcessor,
        val deckEq: DeckEqAudioProcessor,
        val hapticsTap: MusicHapticsTapProcessor?,
        val replayGain: ReplayGainAudioProcessor
    )

    private val streamHealthTracker = StreamHealthTracker()
    @Volatile
    private var isOffloadDisabledByFailure = false
    @Volatile
    private var lastOffloadRequested = false

    private var scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var transitionJob: Job? = null
    @Volatile
    private var transitionRunning = false
    @Volatile
    var lastTransitionEndReason: TransitionEndReason = TransitionEndReason.COMPLETED
        private set
    @Volatile
    private var outgoingDeckFinished = false
    private val _transitionRunningFlow = MutableStateFlow(false)
    val transitionRunningFlow: StateFlow<Boolean> = _transitionRunningFlow.asStateFlow()
    private val _playWhenReadyFlow = MutableStateFlow(false)

    private lateinit var playerA: ExoPlayer
    private lateinit var playerB: ExoPlayer
    private var playerASeparationBinding: SeparationPlaybackBinding? = null
    private var playerBSeparationBinding: SeparationPlaybackBinding? = null
    private var playerAFloatOutput: Boolean = false
    private var playerBFloatOutput: Boolean = false
    private var isRebuildingPlayers: Boolean = false
    private var pendingFloatOutputSync: Boolean = false
    private var pendingFloatOutputRestoreOnTrackChange: Boolean = false
    
    // Player-specific child audio processors to avoid shared-state concurrency bugs in crossfades
    private var playerABassBoost: RhythmBassBoostProcessor? = null
    private var playerBBassBoost: RhythmBassBoostProcessor? = null
    private var playerASpatialization: RhythmSpatializationProcessor? = null
    private var playerBSpatialization: RhythmSpatializationProcessor? = null
    private var playerAMono: RhythmMonoAudioProcessor? = null
    private var playerBMono: RhythmMonoAudioProcessor? = null
    private var playerAViper: chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor? = null
    private var playerBViper: chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor? = null
    private var playerAParametricEq: RhythmParametricEqAudioProcessor? = null
    private var playerBParametricEq: RhythmParametricEqAudioProcessor? = null
    private var playerADownmix: SurroundDownmixAudioProcessor? = null
    private var playerBDownmix: SurroundDownmixAudioProcessor? = null
    private var playerASampleRateCap: SampleRateCapAudioProcessor? = null
    private var playerBSampleRateCap: SampleRateCapAudioProcessor? = null
    private var playerADeckEq: DeckEqAudioProcessor? = null
    private var playerBDeckEq: DeckEqAudioProcessor? = null
    private var playerAHapticsTap: MusicHapticsTapProcessor? = null
    private var playerBHapticsTap: MusicHapticsTapProcessor? = null
    private lateinit var playerAReplayGain: ReplayGainAudioProcessor
    private lateinit var playerBReplayGain: ReplayGainAudioProcessor
    private var activeReplayGainProcessor: ReplayGainAudioProcessor? = null
    private var userVolume: Float = 1.0f
    @Volatile
    var isInternalVolumeAdjustment: Boolean = false

    @Volatile
    private var internalTempoSyncActive: Boolean = false
    private var preTempoSyncPlaybackParameters: PlaybackParameters? = null

    val isInternalTempoSyncActive: Boolean
        get() = internalTempoSyncActive

    private var pendingTargetIndex: Int = 0

    private val _pipelineTelemetry = MutableStateFlow(AudioPipelineTelemetry())
    val pipelineTelemetry: StateFlow<AudioPipelineTelemetry> = _pipelineTelemetry.asStateFlow()

    private val onPlayerSwappedListeners = mutableListOf<(Player) -> Unit>()

    // Active Audio Session ID Flow — used for equalizer re-attachment
    private val _activeAudioSessionId = MutableStateFlow(0)
    val activeAudioSessionId: StateFlow<Int> = _activeAudioSessionId.asStateFlow()

    private val _currentEngineFormat = MutableStateFlow<EngineAudioFormat?>(null)
    val currentEngineFormat: StateFlow<EngineAudioFormat?> = _currentEngineFormat.asStateFlow()

    private val telemetryTracker = PlayerTelemetryTracker<Player>()
    private val analyticsListenersByPlayer = java.util.IdentityHashMap<ExoPlayer, AnalyticsListener>()

    private fun attachAnalyticsListener(targetPlayer: ExoPlayer) {
        detachAnalyticsListener(targetPlayer)
        val listener = object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                telemetryTracker.recordDecoderInitialized(targetPlayer, decoderName)
                val format = targetPlayer.audioFormat
                    ?: targetPlayer.currentTracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO)
                if (format != null && masterPlayer === targetPlayer) {
                    _currentEngineFormat.value = EngineAudioFormat(format, decoderName)
                }
                if (SeparationDiagnostics.enabled) {
                    SeparationDiagnostics.event(
                        "DECODER_INIT",
                        "name=$decoderName initMs=$initializationDurationMs " +
                            "fmt=${format?.sampleMimeType} ${format?.sampleRate}Hz ch=${format?.channelCount}"
                    )
                }
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: androidx.media3.common.Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?
            ) {
                if (masterPlayer === targetPlayer) {
                    val decoderName = telemetryTracker.getDecoderName(targetPlayer)
                    _currentEngineFormat.value = EngineAudioFormat(format, decoderName)
                }
                if (SeparationDiagnostics.enabled) {
                    SeparationDiagnostics.event(
                        "DECODER_FORMAT",
                        "fmt=${format.sampleMimeType} ${format.sampleRate}Hz ch=${format.channelCount} " +
                            "pcm=${format.pcmEncoding} decoder=${telemetryTracker.getDecoderName(targetPlayer)}"
                    )
                }
            }
        }
        analyticsListenersByPlayer[targetPlayer] = listener
        targetPlayer.addAnalyticsListener(listener)
    }

    private fun detachAnalyticsListener(targetPlayer: ExoPlayer) {
        analyticsListenersByPlayer.remove(targetPlayer)?.let { listener ->
            targetPlayer.removeAnalyticsListener(listener)
        }
        telemetryTracker.clearPlayer(targetPlayer)
    }

    // Audio Focus Management — managed manually so both players share a single focus request
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var isFocusLossPause = false

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                Log.d(TAG, "AudioFocus LOSS. Pausing both players.")
                isFocusLossPause = false
                playerA.playWhenReady = false
                playerB.playWhenReady = false
                abandonAudioFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                Log.d(TAG, "AudioFocus LOSS_TRANSIENT. Pausing.")
                isFocusLossPause = true
                playerA.playWhenReady = false
                playerB.playWhenReady = false
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                Log.d(TAG, "AudioFocus GAIN. Resuming if paused by loss.")
                if (isFocusLossPause) {
                    isFocusLossPause = false
                    playerA.playWhenReady = true
                    if (transitionRunning && !outgoingDeckFinished) playerB.playWhenReady = true
                }
            }
        }
    }

    // Listener attached to the active master player (playerA) for audio focus management
    private val masterPlayerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            _playWhenReadyFlow.value = playWhenReady
            if (::playerA.isInitialized) {
                playerA.setWakeMode(if (playWhenReady) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
            }
            if (playWhenReady) {
                requestAudioFocus()
                if (
                    transitionRunning &&
                    !outgoingDeckFinished &&
                    ::playerB.isInitialized &&
                    playerB.playbackState != Player.STATE_ENDED
                ) {
                    playerB.playWhenReady = true
                }
            } else {
                if (transitionRunning && ::playerB.isInitialized) {
                    playerB.playWhenReady = false
                }
                if (!isFocusLossPause) {
                    abandonAudioFocus()
                }
            }
        }
        
        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            _activeAudioSessionId.value = audioSessionId
            Log.d(TAG, "Audio session ID changed: $audioSessionId")
        }
        
        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
            Log.d(TAG, "Tracks changed")
            val format = tracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO) ?: (masterPlayer as? ExoPlayer)?.audioFormat
            if (format != null) {
                val info = ReplayGainUtil.parse(format)
                masterPlayer.currentMediaItem?.mediaId?.let { id ->
                    ReplayGainCache.put(id, info)
                }
                activeReplayGainProcessor?.setRootFormat(format)
                val currentDec = telemetryTracker.getDecoderName(masterPlayer)
                _currentEngineFormat.value = EngineAudioFormat(format, currentDec)
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (pendingFloatOutputRestoreOnTrackChange && !isTransitionRunning()) {
                pendingFloatOutputRestoreOnTrackChange = false
                syncFloatOutputConfiguration()
            }
        }

        override fun onVolumeChanged(volume: Float) {
            if (!transitionRunning && !isInternalVolumeAdjustment) {
                userVolume = volume
                Log.d(TAG, "User volume updated: $userVolume")
            }
        }
    }

    fun setUserVolume(volume: Float) {
        userVolume = volume.coerceIn(0f, 1f)
        if (::playerA.isInitialized) {
            playerA.volume = userVolume
        }
    }

    fun getUserVolume(): Float = userVolume

    fun addPlayerSwapListener(listener: (Player) -> Unit) {
        onPlayerSwappedListeners.add(listener)
    }

    fun removePlayerSwapListener(listener: (Player) -> Unit) {
        onPlayerSwappedListeners.remove(listener)
    }

    /** The master player instance that should be connected to the MediaSession. */
    val masterPlayer: Player
        get() = playerA

    /**
     * Arms a one-shot hidden pre-roll for a manual seek on the current master deck and returns the
     * raw deck seek target in milliseconds, or null when the host must seek normally.
     *
     * Why this lives on the engine: the service exposes a logical forwarding player to
     * MediaSession/UI, while the separation binding is attached to the raw deck player that may
     * switch during crossfade. Keeping the lookup here follows the current master binding and
     * prevents a manual seek during a crossfade from arming the wrong deck.
     */
    fun prepareHiddenSeekPreroll(targetPositionMs: Long, trackKey: String? = null): Long? {
        if (!::playerA.isInitialized || isTransitionRunning()) return null
        return playerASeparationBinding?.prepareHiddenSeekPreroll(targetPositionMs, trackKey)
    }

    /** Cancels a pending hidden pre-roll when a non-hidden seek/track transition supersedes it. */
    fun cancelHiddenSeekPreroll() {
        if (::playerA.isInitialized) {
            playerASeparationBinding?.cancelHiddenSeekPreroll()
        }
    }

    /** Whether the master binding still needs logical-position masking for an active hidden seek. */
    fun isHiddenSeekPrerollDisplayActive(): Boolean {
        if (!::playerA.isInitialized) return false
        return playerASeparationBinding?.isHiddenSeekPrerollDisplayActive() == true
    }

    fun isTransitionRunning(): Boolean = transitionRunning || transitionJob?.isActive == true

    fun getAudioSessionId(): Int = if (::playerA.isInitialized) playerA.audioSessionId else 0

    @Volatile
    private var preferredAudioDevice: AudioDeviceInfo? = null

    fun setPreferredAudioDevice(device: AudioDeviceInfo?) {
        val routeChanged = preferredAudioDevice?.id != device?.id
        preferredAudioDevice = device
        if (::playerA.isInitialized) {
            try { playerA.setPreferredAudioDevice(device) } catch (e: Exception) { Log.w(TAG, "Failed to set preferred device on playerA", e) }
        }
        if (::playerB.isInitialized) {
            try { playerB.setPreferredAudioDevice(device) } catch (e: Exception) { Log.w(TAG, "Failed to set preferred device on playerB", e) }
        }
        if (routeChanged) {
            // Why notify explicitly: routing between two already-connected outputs (e.g. speaker
            // and USB DAC) does not trigger AudioDeviceCallback added/removed events, yet still
            // invalidates downstream latency calibration on active separation sinks.
            separationHooks?.onAudioRouteChanged()
        }
    }

    private fun closeSeparationBindings() {
        playerASeparationBinding?.close()
        playerASeparationBinding = null
        playerBSeparationBinding?.close()
        playerBSeparationBinding = null
    }

    private fun createDeckProcessors(
        appSettings: AppSettings,
        isBitPerfectRouting: Boolean
    ): DeckProcessors {
        return DeckProcessors(
            bass = bassBoostProcessor?.let { RhythmBassBoostProcessor().apply { setParent(it) } },
            spatial = spatializationProcessor?.let { RhythmSpatializationProcessor().apply { setParent(it) } },
            mono = monoProcessor?.let { RhythmMonoAudioProcessor().apply { setParent(it) } },
            viper = viperProcessor?.let {
                chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor().apply { setParent(it) }
            },
            peq = parametricEqProcessor?.let { RhythmParametricEqAudioProcessor().apply { setParent(it) } },
            downmix = SurroundDownmixAudioProcessor().apply {
                setEnabled(!isBitPerfectRouting && appSettings.playbackPrefs.surroundDownmixEnabled.value)
            },
            rateCap = SampleRateCapAudioProcessor().apply {
                setMaxSampleRateHz(if (isBitPerfectRouting) 0 else appSettings.playbackPrefs.sampleRateCapHz.value)
            },
            deckEq = DeckEqAudioProcessor(),
            hapticsTap = hapticsController?.let { MusicHapticsTapProcessor(it) },
            replayGain = ReplayGainAudioProcessor().also {
                applyReplayGainSettingsOnProcessor(it, !isBitPerfectRouting && appSettings.replayGain.value)
            }
        )
    }

    private fun assignDeckAProcessors(processors: DeckProcessors) {
        playerABassBoost = processors.bass
        playerASpatialization = processors.spatial
        playerAMono = processors.mono
        playerAViper = processors.viper
        playerAParametricEq = processors.peq
        playerADownmix = processors.downmix
        playerASampleRateCap = processors.rateCap
        playerADeckEq = processors.deckEq
        playerAHapticsTap = processors.hapticsTap
        playerAReplayGain = processors.replayGain
    }

    private fun assignDeckBProcessors(processors: DeckProcessors) {
        playerBBassBoost = processors.bass
        playerBSpatialization = processors.spatial
        playerBMono = processors.mono
        playerBViper = processors.viper
        playerBParametricEq = processors.peq
        playerBDownmix = processors.downmix
        playerBSampleRateCap = processors.rateCap
        playerBDeckEq = processors.deckEq
        playerBHapticsTap = processors.hapticsTap
        playerBReplayGain = processors.replayGain
    }

    private fun resolveFloatOutputPref(
        appSettings: AppSettings,
        force16BitForTempoSync: Boolean = false
    ): Boolean {
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
        // Preserve high-res PCM in Bit-Perfect routing (DefaultAudioSink truncates 24/32-bit to 16-bit
        // whenever enableFloatOutput is false) while keeping 16-bit tracks untouched at native 16-bit.
        val requires16BitOnly = force16BitForTempoSync ||
            appSettings.skipSilenceEnabled.value ||
            isPlaybackRateModified(appSettings.playbackSpeed.value, appSettings.playbackPitch.value)
        return UsbBitPerfectPolicy.resolveEffectiveFloatOutputForEngine(
            floatSettingEnabled = appSettings.audioEngineFloatOutput.value,
            hiFiSupported = HiFiCapabilityChecker.isSupported(),
            isBitPerfectRouting = isBitPerfectRouting,
            requires16BitOnly = requires16BitOnly
        )
    }

    private fun computeTargetPlaybackParameters(appSettings: AppSettings): PlaybackParameters {
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
        return if (isBitPerfectRouting) {
            PlaybackParameters.DEFAULT
        } else {
            val speed = appSettings.playbackSpeed.value.coerceIn(0.25f, 3.0f)
            val pitch = appSettings.playbackPitch.value.coerceIn(0.5f, 2.0f)
            PlaybackParameters(speed, pitch)
        }
    }

    private fun buildDeckPlayer(
        processors: DeckProcessors,
        separationBinding: SeparationPlaybackBinding?,
        floatOutputPref: Boolean
    ): ExoPlayer {
        return buildPlayer(
            handleAudioFocus = false,
            bassProcessor = processors.bass,
            spatialProcessor = processors.spatial,
            monoProcessor = processors.mono,
            replayGainProcessor = processors.replayGain,
            viperProcessor = processors.viper,
            parametricEqProcessor = processors.peq,
            downmixProcessor = processors.downmix,
            sampleRateCapProcessor = processors.rateCap,
            deckEqProcessor = processors.deckEq,
            hapticsTapProcessor = processors.hapticsTap,
            separationBinding = separationBinding,
            floatOutputPref = floatOutputPref
        )
    }

    private fun syncFloatOutputConfiguration() {
        if (isReleased || isRebuildingPlayers || !::playerA.isInitialized || !::playerB.isInitialized) return
        if (isTransitionRunning()) {
            // Defer tearing down active decks until the overlap transition finishes so we never
            // release a player referenced by performOverlapTransition.
            pendingFloatOutputSync = true
            return
        }
        val appSettings = AppSettings.getInstance(appContext)
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
        val requires16BitOnly = appSettings.skipSilenceEnabled.value ||
            isPlaybackRateModified(appSettings.playbackSpeed.value, appSettings.playbackPitch.value)
        val floatSettingEnabled = appSettings.audioEngineFloatOutput.value
        val hiFiSupported = HiFiCapabilityChecker.isSupported()

        val rebuildMaster = shouldRebuildForFloatOutputChange(
            configuredFloatOutput = playerAFloatOutput,
            floatSettingEnabled = floatSettingEnabled,
            hiFiSupported = hiFiSupported,
            isBitPerfectRouting = isBitPerfectRouting,
            requires16BitOnly = requires16BitOnly
        )
        val rebuildStandby = shouldRebuildForFloatOutputChange(
            configuredFloatOutput = playerBFloatOutput,
            floatSettingEnabled = floatSettingEnabled,
            hiFiSupported = hiFiSupported,
            isBitPerfectRouting = isBitPerfectRouting,
            requires16BitOnly = requires16BitOnly
        )
        if (!rebuildMaster) {
            pendingFloatOutputRestoreOnTrackChange = false
        }
        if (!rebuildMaster && !rebuildStandby) return

        val targetFloatOutput = UsbBitPerfectPolicy.resolveEffectiveFloatOutputForEngine(
            floatSettingEnabled = floatSettingEnabled,
            hiFiSupported = hiFiSupported,
            isBitPerfectRouting = isBitPerfectRouting,
            requires16BitOnly = requires16BitOnly
        )
        if (!rebuildMaster) {
            rebuildStandbyPlayer(
                appSettings = appSettings,
                targetFloatOutput = targetFloatOutput,
                preservePreparedMedia = true
            )
            return
        }
        rebuildPlayersForFloatOutput(
            appSettings = appSettings,
            rebuildStandby = rebuildStandby,
            targetFloatOutput = targetFloatOutput
        )
    }

    private fun syncStandbyFloatOutputConfiguration(force16BitForTempoSync: Boolean) {
        if (isReleased || isRebuildingPlayers || isTransitionRunning() || !::playerB.isInitialized) return
        val appSettings = AppSettings.getInstance(appContext)
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
        val requires16BitOnly = force16BitForTempoSync ||
            appSettings.skipSilenceEnabled.value ||
            isPlaybackRateModified(appSettings.playbackSpeed.value, appSettings.playbackPitch.value)
        val floatSettingEnabled = appSettings.audioEngineFloatOutput.value
        val hiFiSupported = HiFiCapabilityChecker.isSupported()
        if (!shouldRebuildForFloatOutputChange(
                configuredFloatOutput = playerBFloatOutput,
                floatSettingEnabled = floatSettingEnabled,
                hiFiSupported = hiFiSupported,
                isBitPerfectRouting = isBitPerfectRouting,
                requires16BitOnly = requires16BitOnly
            )
        ) {
            return
        }
        val targetFloatOutput = UsbBitPerfectPolicy.resolveEffectiveFloatOutputForEngine(
            floatSettingEnabled = floatSettingEnabled,
            hiFiSupported = hiFiSupported,
            isBitPerfectRouting = isBitPerfectRouting,
            requires16BitOnly = requires16BitOnly
        )
        rebuildStandbyPlayer(
            appSettings = appSettings,
            targetFloatOutput = targetFloatOutput,
            preservePreparedMedia = false
        )
    }

    private fun rebuildStandbyPlayer(
        appSettings: AppSettings,
        targetFloatOutput: Boolean,
        preservePreparedMedia: Boolean
    ) {
        val oldPlayerB = playerB
        val oldBindingB = playerBSeparationBinding
        val oldBViper = playerBViper
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
        val newProcessorsB = createDeckProcessors(appSettings, isBitPerfectRouting)
        val newBindingB = separationHooks?.createBinding(isPrimary = false)
        var newPlayerB: ExoPlayer? = null
        try {
            newPlayerB = buildDeckPlayer(newProcessorsB, newBindingB, targetFloatOutput)
        } catch (t: Throwable) {
            newBindingB?.close()
            newProcessorsB.viper?.setParent(null)
            try { newPlayerB?.release() } catch (_: Exception) {}
            Log.e(TAG, "Failed to rebuild standby player for floatOutput=$targetFloatOutput", t)
            return
        }

        val mediaItems = if (preservePreparedMedia && oldPlayerB.mediaItemCount > 0) {
            List(oldPlayerB.mediaItemCount) { oldPlayerB.getMediaItemAt(it) }
        } else {
            emptyList()
        }
        val currentIndex = oldPlayerB.currentMediaItemIndex.takeIf { it in mediaItems.indices } ?: 0
        // Leave live items at C.TIME_UNSET so Media3 rejoins the live edge instead of seeking to 0.
        val currentPositionMs = if (mediaItems.isNotEmpty() && !oldPlayerB.isCurrentMediaItemLive) {
            oldPlayerB.currentPosition.coerceAtLeast(0L)
        } else {
            C.TIME_UNSET
        }
        val wasPrepared = preservePreparedMedia && oldPlayerB.playbackState != Player.STATE_IDLE
        val repeatMode = oldPlayerB.repeatMode
        val shuffleModeEnabled = oldPlayerB.shuffleModeEnabled
        val shuffleIndices = if (shuffleModeEnabled && mediaItems.isNotEmpty()) extractShuffleIndices(oldPlayerB) else null
        val targetParams = if (::playerA.isInitialized) {
            playerA.playbackParameters
        } else {
            computeTargetPlaybackParameters(appSettings)
        }

        detachAnalyticsListener(oldPlayerB)
        oldPlayerB.playWhenReady = false
        oldPlayerB.setWakeMode(C.WAKE_MODE_NONE)
        oldPlayerB.stop()

        playerB = newPlayerB
        playerBSeparationBinding = newBindingB
        playerBFloatOutput = targetFloatOutput
        assignDeckBProcessors(newProcessorsB)

        newPlayerB.repeatMode = repeatMode
        newPlayerB.shuffleModeEnabled = shuffleModeEnabled
        newPlayerB.playbackParameters = targetParams
        newPlayerB.volume = 0f
        if (mediaItems.isNotEmpty()) {
            mediaItems[currentIndex].mediaId.let { mediaId ->
                ReplayGainCache.get(mediaId)?.let { newProcessorsB.replayGain.setTags(it) }
            }
            newPlayerB.setMediaItems(mediaItems, currentIndex, currentPositionMs)
            if (shuffleModeEnabled && shuffleIndices != null && shuffleIndices.size == mediaItems.size) {
                newPlayerB.setShuffleOrder(RhythmShuffleOrder(shuffleIndices))
            }
            if (wasPrepared) {
                newPlayerB.prepare()
            }
            newPlayerB.pause()
        }
        newPlayerB.playWhenReady = false
        attachAnalyticsListener(newPlayerB)

        oldBindingB?.close()
        try { oldPlayerB.release() } catch (e: Exception) {
            Log.w(TAG, "Failed to release rebuilt standby player", e)
        }
        // Detach child Viper processor after release so it is removed from parent.childProcessors.
        oldBViper?.setParent(null)
        Log.i(TAG, "Rebuilt standby player for floatOutput=$targetFloatOutput")
        PlaybackDiagnosticsLog.recordEvent("engine rebuildStandby float=$targetFloatOutput")
    }

    private fun rebuildPlayersForFloatOutput(
        appSettings: AppSettings,
        rebuildStandby: Boolean,
        targetFloatOutput: Boolean
    ) {
        PlaybackDiagnosticsLog.recordEvent(
            "engine rebuildPlayers start float=$targetFloatOutput standby=$rebuildStandby"
        )
        isRebuildingPlayers = true
        try {
            val oldPlayerA = playerA
            val oldBindingA = playerASeparationBinding
            val oldAViper = playerAViper
            val oldPlayerB = playerB
            val oldBindingB = playerBSeparationBinding
            val oldBViper = playerBViper
            val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"

            // Allocate fresh child processors and non-primary separation bindings before stopping
            // the old decks so build failures leave playback untouched and the separation
            // coordinator never drops to zero bindings mid-swap.
            val newProcessorsA = createDeckProcessors(appSettings, isBitPerfectRouting)
            val newBindingA = separationHooks?.createBinding(isPrimary = false)
            var newPlayerA: ExoPlayer? = null
            var newProcessorsB: DeckProcessors? = null
            var newBindingB: SeparationPlaybackBinding? = null
            var newPlayerB: ExoPlayer? = null
            try {
                newPlayerA = buildDeckPlayer(newProcessorsA, newBindingA, targetFloatOutput)
                if (rebuildStandby) {
                    val procsB = createDeckProcessors(appSettings, isBitPerfectRouting)
                    newProcessorsB = procsB
                    newBindingB = separationHooks?.createBinding(isPrimary = false)
                    newPlayerB = buildDeckPlayer(procsB, newBindingB, targetFloatOutput)
                }
            } catch (t: Throwable) {
                newBindingA?.close()
                newBindingB?.close()
                newProcessorsA.viper?.setParent(null)
                newProcessorsB?.viper?.setParent(null)
                try { newPlayerA?.release() } catch (_: Exception) {}
                try { newPlayerB?.release() } catch (_: Exception) {}
                Log.e(TAG, "Failed to rebuild players for floatOutput=$targetFloatOutput", t)
                return
            }

            val wasPrepared = oldPlayerA.playbackState != Player.STATE_IDLE
            // Guard on STATE_ENDED so rebuilding after playback finishes does not replay the track.
            val shouldPlay = oldPlayerA.playWhenReady && oldPlayerA.playbackState != Player.STATE_ENDED
            val mediaItems = if (oldPlayerA.mediaItemCount > 0) {
                List(oldPlayerA.mediaItemCount) { oldPlayerA.getMediaItemAt(it) }
            } else {
                emptyList()
            }
            val currentIndex = oldPlayerA.currentMediaItemIndex.takeIf { it in mediaItems.indices } ?: 0
            // Leave live items at C.TIME_UNSET so Media3 rejoins the live edge instead of seeking to 0.
            val currentPositionMs = if (mediaItems.isNotEmpty() && !oldPlayerA.isCurrentMediaItemLive) {
                oldPlayerA.currentPosition.coerceAtLeast(0L)
            } else {
                C.TIME_UNSET
            }
            val repeatMode = oldPlayerA.repeatMode
            val shuffleModeEnabled = oldPlayerA.shuffleModeEnabled
            val shuffleIndices = if (shuffleModeEnabled && mediaItems.isNotEmpty()) extractShuffleIndices(oldPlayerA) else null
            val pauseAtEndOfMediaItems = oldPlayerA.pauseAtEndOfMediaItems
            val targetParams = computeTargetPlaybackParameters(appSettings)
            val previousFormat = _currentEngineFormat.value?.format

            // Remove masterPlayerListener before stopping oldPlayerA so audio focus is kept
            // across the rebuild when playback resumes immediately.
            oldPlayerA.removeListener(masterPlayerListener)
            detachAnalyticsListener(oldPlayerA)
            oldPlayerA.playWhenReady = false
            oldPlayerA.setWakeMode(C.WAKE_MODE_NONE)
            oldPlayerA.stop()
            if (rebuildStandby) {
                detachAnalyticsListener(oldPlayerB)
                oldPlayerB.playWhenReady = false
                oldPlayerB.setWakeMode(C.WAKE_MODE_NONE)
                oldPlayerB.stop()
            }

            playerA = newPlayerA
            playerASeparationBinding = newBindingA
            playerAFloatOutput = targetFloatOutput
            assignDeckAProcessors(newProcessorsA)
            activeReplayGainProcessor = newProcessorsA.replayGain

            if (rebuildStandby && newPlayerB != null && newProcessorsB != null) {
                playerB = newPlayerB
                playerBSeparationBinding = newBindingB
                playerBFloatOutput = targetFloatOutput
                assignDeckBProcessors(newProcessorsB)
                newPlayerB.volume = 0f
                newPlayerB.playbackParameters = targetParams
                attachAnalyticsListener(newPlayerB)
            } else {
                playerB.playbackParameters = targetParams
            }

            val currentMediaId = mediaItems.getOrNull(currentIndex)?.mediaId
            val cachedTags = currentMediaId?.let { ReplayGainCache.get(it) }
            if (cachedTags != null) {
                newProcessorsA.replayGain.setTags(cachedTags)
            } else if (previousFormat != null) {
                newProcessorsA.replayGain.setRootFormat(previousFormat)
            }

            newPlayerA.repeatMode = repeatMode
            newPlayerA.shuffleModeEnabled = shuffleModeEnabled
            newPlayerA.pauseAtEndOfMediaItems = pauseAtEndOfMediaItems
            newPlayerA.playbackParameters = targetParams
            newPlayerA.volume = userVolume
            if (mediaItems.isNotEmpty()) {
                newPlayerA.setMediaItems(mediaItems, currentIndex, currentPositionMs)
                if (shuffleModeEnabled && shuffleIndices != null && shuffleIndices.size == mediaItems.size) {
                    newPlayerA.setShuffleOrder(RhythmShuffleOrder(shuffleIndices))
                }
                if (wasPrepared) {
                    newPlayerA.prepare()
                }
            } else {
                _currentEngineFormat.value = null
            }
            newPlayerA.setWakeMode(if (shouldPlay) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
            newPlayerA.playWhenReady = shouldPlay

            // Promote newBindingA only after oldPlayerA is stopped and newPlayerA is configured.
            newBindingA?.markAsPrimary()
            newPlayerA.addListener(masterPlayerListener)
            attachAnalyticsListener(newPlayerA)
            _playWhenReadyFlow.value = shouldPlay
            _activeAudioSessionId.value = newPlayerA.audioSessionId
            if (shouldPlay) {
                requestAudioFocus()
            }
            pendingFloatOutputRestoreOnTrackChange = false

            // Notify MediaSession and TransitionController while oldPlayerA is still unreleased so
            // they can safely detach listeners from it before release().
            onPlayerSwappedListeners.toList().forEach { it(newPlayerA) }

            oldBindingA?.close()
            try { oldPlayerA.release() } catch (e: Exception) {
                Log.w(TAG, "Failed to release rebuilt master player", e)
            }
            // Detach discarded child Viper processors after release so they leave parent.childProcessors.
            oldAViper?.setParent(null)
            if (rebuildStandby) {
                oldBindingB?.close()
                try { oldPlayerB.release() } catch (e: Exception) {
                    Log.w(TAG, "Failed to release rebuilt standby player", e)
                }
                oldBViper?.setParent(null)
            }
            Log.i(
                TAG,
                "Rebuilt player(s) for floatOutput=$targetFloatOutput " +
                    "(rebuildStandby=$rebuildStandby, items=${mediaItems.size}, pos=$currentPositionMs)"
            )
            PlaybackDiagnosticsLog.recordEvent(
                "engine rebuildPlayers done float=$targetFloatOutput standby=$rebuildStandby " +
                    "items=${mediaItems.size} pos=${currentPositionMs}ms"
            )
        } finally {
            isRebuildingPlayers = false
        }
    }

    private fun handleTransitionEnded(usedTempoSync: Boolean) {
        if (isReleased || !::playerA.isInitialized || !::playerB.isInitialized) return
        if (pendingFloatOutputSync) {
            pendingFloatOutputSync = false
            syncFloatOutputConfiguration()
            updatePlaybackParameters()
            updateTrackSelectionParameters()
            return
        }
        if (usedTempoSync && !playerAFloatOutput) {
            val appSettings = AppSettings.getInstance(appContext)
            val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"
            val requires16BitOnly = appSettings.skipSilenceEnabled.value ||
                isPlaybackRateModified(appSettings.playbackSpeed.value, appSettings.playbackPitch.value)
            if (shouldRebuildForFloatOutputChange(
                    configuredFloatOutput = false,
                    floatSettingEnabled = appSettings.audioEngineFloatOutput.value,
                    hiFiSupported = HiFiCapabilityChecker.isSupported(),
                    isBitPerfectRouting = isBitPerfectRouting,
                    requires16BitOnly = requires16BitOnly
                )
            ) {
                // Defer restoring float output until the next track boundary so a crossfaded track
                // does not stutter mid-song right after its tempo-sync fade relaxes back to 1.0x.
                pendingFloatOutputRestoreOnTrackChange = true
            }
        }
    }

    private var isReleased = false

    fun initialize() {
        if (!isReleased && ::playerA.isInitialized && playerA.applicationLooper.thread.isAlive) return

        // Recreate the scope if it was cancelled by a previous release()
        if (!scope.isActive) {
            scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
        }

        // Close bindings before releasing players so listeners detach synchronously on the main looper.
        closeSeparationBindings()
        if (::playerA.isInitialized) {
            try {
                detachAnalyticsListener(playerA)
                playerA.release()
            } catch (_: Exception) {}
        }
        // Detach child Viper processors after release so they are removed from parent.childProcessors.
        playerAViper?.setParent(null)
        if (::playerB.isInitialized) {
            try {
                detachAnalyticsListener(playerB)
                playerB.release()
            } catch (_: Exception) {}
        }
        playerBViper?.setParent(null)

        // Instantiate child processors and apply settings initially
        val appSettings = AppSettings.getInstance(appContext)
        val bitPerfectInit = appSettings.effectiveAudioRoutingMode.value == "app"
        val processorsA = createDeckProcessors(appSettings, bitPerfectInit)
        val processorsB = createDeckProcessors(appSettings, bitPerfectInit)
        assignDeckAProcessors(processorsA)
        assignDeckBProcessors(processorsB)
        val initFloatOutput = resolveFloatOutputPref(appSettings)

        // Give each deck its own binding so overlapping crossfade tracks isolate recurrent caches
        // while sharing a single native inference session and worker thread pool.
        val bindingA = separationHooks?.createBinding(isPrimary = true)
        playerA = try {
            buildDeckPlayer(processorsA, bindingA, initFloatOutput)
        } catch (t: Throwable) {
            bindingA?.close()
            processorsA.viper?.setParent(null)
            processorsB.viper?.setParent(null)
            throw t
        }
        playerASeparationBinding = bindingA
        playerAFloatOutput = initFloatOutput

        val bindingB = separationHooks?.createBinding(isPrimary = false)
        playerB = try {
            buildDeckPlayer(processorsB, bindingB, initFloatOutput)
        } catch (t: Throwable) {
            bindingB?.close()
            processorsB.viper?.setParent(null)
            throw t
        }
        playerBSeparationBinding = bindingB
        playerBFloatOutput = initFloatOutput
        pendingFloatOutputSync = false
        pendingFloatOutputRestoreOnTrackChange = false
        isRebuildingPlayers = false

        val initVolume = if (appSettings.useSystemVolume.value) 1.0f else appSettings.appVolume.value
        userVolume = initVolume
        playerA.volume = initVolume

        val initSpeed = appSettings.playbackSpeed.value.coerceIn(0.25f, 3.0f)
        val initPitch = appSettings.playbackPitch.value.coerceIn(0.5f, 2.0f)
        val initParams = if (bitPerfectInit) PlaybackParameters.DEFAULT else PlaybackParameters(initSpeed, initPitch)
        playerA.playbackParameters = initParams
        playerB.playbackParameters = initParams

        playerA.addListener(masterPlayerListener)
        attachAnalyticsListener(playerA)
        attachAnalyticsListener(playerB)
        activeReplayGainProcessor = processorsA.replayGain

        _activeAudioSessionId.value = playerA.audioSessionId

        isReleased = false
        Log.d(TAG, "RhythmPlayerEngine initialized. SessionA=${playerA.audioSessionId}, initialVolume=$initVolume, speed=$initSpeed, pitch=$initPitch")

        // Reactively update track selection parameters when settings change
        scope.launch {
            launch { appSettings.crossfade.collect { updateTrackSelectionParameters() } }
            launch { appSettings.equalizerEnabled.collect { updateTrackSelectionParameters() } }
            launch { appSettings.replayGain.collect { updateTrackSelectionParameters() } }
            launch { appSettings.bassBoostEnabled.collect { updateTrackSelectionParameters() } }
            launch { appSettings.virtualizerEnabled.collect { updateTrackSelectionParameters() } }
            launch { appSettings.monoAudioEnabled.collect { updateTrackSelectionParameters() } }
            launch { appSettings.isAudioOffloadActive.collect { updateTrackSelectionParameters() } }
            launch {
                appSettings.effectiveAudioRoutingMode.collect { routingMode ->
                    val bypass = routingMode == "app"
                    playerADownmix?.setEnabled(!bypass && appSettings.playbackPrefs.surroundDownmixEnabled.value)
                    playerBDownmix?.setEnabled(!bypass && appSettings.playbackPrefs.surroundDownmixEnabled.value)
                    playerASampleRateCap?.setMaxSampleRateHz(if (bypass) 0 else appSettings.playbackPrefs.sampleRateCapHz.value)
                    playerBSampleRateCap?.setMaxSampleRateHz(if (bypass) 0 else appSettings.playbackPrefs.sampleRateCapHz.value)
                    setSkipSilenceEnabled(if (bypass) false else appSettings.skipSilenceEnabled.value)
                    syncFloatOutputConfiguration()
                    updatePlaybackParameters()
                    updateTrackSelectionParameters()
                }
            }
            launch {
                appSettings.playbackSpeed.collect {
                    syncFloatOutputConfiguration()
                    updatePlaybackParameters()
                    updateTrackSelectionParameters()
                }
            }
            launch {
                appSettings.playbackPitch.collect {
                    syncFloatOutputConfiguration()
                    updatePlaybackParameters()
                    updateTrackSelectionParameters()
                }
            }
            launch { appSettings.gaplessPlayback.collect { updateTrackSelectionParameters() } }
            launch {
                appSettings.skipSilenceEnabled.collect {
                    syncFloatOutputConfiguration()
                    updateTrackSelectionParameters()
                }
            }
            launch {
                appSettings.playbackPrefs.surroundDownmixEnabled.collect { enabled ->
                    val bypass = appSettings.effectiveAudioRoutingMode.value == "app"
                    playerADownmix?.setEnabled(!bypass && enabled)
                    playerBDownmix?.setEnabled(!bypass && enabled)
                }
            }
            launch {
                appSettings.playbackPrefs.sampleRateCapHz.collect { cap ->
                    val bypass = appSettings.effectiveAudioRoutingMode.value == "app"
                    playerASampleRateCap?.setMaxSampleRateHz(if (bypass) 0 else cap)
                    playerBSampleRateCap?.setMaxSampleRateHz(if (bypass) 0 else cap)
                }
            }
            launch {
                try {
                    chromahub.rhythm.app.infrastructure.audio.viper.ViperSettingsRepository.getInstance(appContext)
                        .configFlow.collect { updateTrackSelectionParameters() }
                } catch (_: Exception) {}
            }
        }
    }

    private fun requestAudioFocus() {
        if (audioFocusRequest != null) return

        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()

        val result = audioManager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            audioFocusRequest = request
        } else {
            Log.w(TAG, "AudioFocus Request Failed: $result")
            playerA.playWhenReady = false
        }
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let {
            audioManager.abandonAudioFocusRequest(it)
            audioFocusRequest = null
        }
    }

    private fun buildPlayer(
        handleAudioFocus: Boolean,
        bassProcessor: RhythmBassBoostProcessor? = null,
        spatialProcessor: RhythmSpatializationProcessor? = null,
        monoProcessor: RhythmMonoAudioProcessor? = null,
        replayGainProcessor: ReplayGainAudioProcessor? = null,
        viperProcessor: chromahub.rhythm.app.infrastructure.audio.viper.ViperAudioProcessor? = null,
        parametricEqProcessor: RhythmParametricEqAudioProcessor? = null,
        downmixProcessor: SurroundDownmixAudioProcessor? = null,
        sampleRateCapProcessor: SampleRateCapAudioProcessor? = null,
        deckEqProcessor: DeckEqAudioProcessor? = null,
        hapticsTapProcessor: MusicHapticsTapProcessor? = null,
        separationBinding: SeparationPlaybackBinding? = null,
        floatOutputPref: Boolean = resolveFloatOutputPref(AppSettings.getInstance(appContext))
    ): ExoPlayer {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 1_500, 2_500)
            .setBackBuffer(10_000, false)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val appSettings = AppSettings.getInstance(appContext)
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"

        val mediaCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val defaultDecoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder
            )
            val disabled = appSettings.audioEngineDisabledDecoders.value
            val preferHw = appSettings.audioEnginePreferHardware.value

            val decoders = AudioDecoderPolicy.prioritizeDecoders(
                decoders = defaultDecoders,
                nameOf = { it.name },
                isHardwareOf = { DeviceCapabilitiesProvider.isLikelyHardwareDecoder(it.name) },
                disabledDecoders = disabled,
                preferHardware = preferHw,
                floatOutputActive = floatOutputPref,
                mimeType = mimeType
            )
            decoders
        }

        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink? {
                val processors = mutableListOf<androidx.media3.common.audio.AudioProcessor>()
                if (downmixProcessor != null) {
                    processors.add(downmixProcessor)
                }
                if (sampleRateCapProcessor != null) {
                    processors.add(sampleRateCapProcessor)
                }
                if (replayGainProcessor != null) {
                    processors.add(replayGainProcessor)
                }
                if (parametricEqProcessor != null) {
                    processors.add(parametricEqProcessor)
                }
                if (bassProcessor != null) {
                    processors.add(bassProcessor)
                }
                if (spatialProcessor != null) {
                    processors.add(spatialProcessor)
                }
                if (monoProcessor != null) {
                    processors.add(monoProcessor)
                }
                if (viperProcessor != null) {
                    processors.add(viperProcessor)
                }
                if (deckEqProcessor != null) {
                    processors.add(deckEqProcessor)
                }
                if (hapticsTapProcessor != null) {
                    processors.add(hapticsTapProcessor)
                }
                
                val silenceSkippingDelegate = SilenceSkippingAudioProcessor(
                    /* minimumSilenceDurationUs = */ 500_000L,
                    /* silenceRetentionRatio = */ 0.2f,
                    /* maxSilenceToKeepDurationUs = */ 1_000_000L,
                    /* minVolumeToKeepPercentageWhenMuting = */ 5,
                    /* silenceThresholdLevel = */ 40.toShort()
                )
                val safeSilenceSkippingProcessor = SafeSilenceSkippingAudioProcessor(silenceSkippingDelegate)
                val sonicAudioProcessor = SonicAudioProcessor()
                val allProcessors: Array<androidx.media3.common.audio.AudioProcessor> =
                    (listOf(safeSilenceSkippingProcessor) + processors + sonicAudioProcessor).toTypedArray()
                val processorChain = object : androidx.media3.common.audio.AudioProcessorChain {
                    override fun getAudioProcessors(): Array<androidx.media3.common.audio.AudioProcessor> = allProcessors

                    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
                        sonicAudioProcessor.setSpeed(playbackParameters.speed)
                        sonicAudioProcessor.setPitch(playbackParameters.pitch)
                        return playbackParameters
                    }

                    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean): Boolean {
                        silenceSkippingDelegate.setEnabled(skipSilenceEnabled)
                        return skipSilenceEnabled
                    }

                    override fun getMediaDuration(playoutDuration: Long): Long {
                        return if (sonicAudioProcessor.isActive) sonicAudioProcessor.getMediaDuration(playoutDuration) else playoutDuration
                    }

                    override fun getSkippedOutputFrameCount(): Long {
                        return silenceSkippingDelegate.skippedFrames
                    }
                }
                fun createConfiguredSink(floatEnabled: Boolean): DefaultAudioSink {
                    return DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(floatEnabled)
                        // Why forward enableAudioTrackPlaybackParams (default false) instead of
                        // hardcoding true: Media3's DefaultAudioTrackBufferSizeProvider scales the
                        // 500 ms PCM buffer by AudioTrackAudioOutputProvider's default 8x max
                        // playback speed (4.0 s total) and Android 12+ defaults the streaming start
                        // threshold to the full buffer capacity, severely inflating seek startup
                        // and mix-ratio latency. Forwarding keeps the 500 ms buffer via
                        // SonicAudioProcessor; the upstream #666 high-res float boundary is handled by
                        // rebuilding decks when 16-bit processing flips at runtime.
                        .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                        .setAudioProcessorChain(processorChain)
                        .build().apply {
                            val defaultOutputProvider =
                                androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build()
                            val usbProvider = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                BitPerfectUsbAudioOutputProvider(context, delegate = defaultOutputProvider) {
                                    appSettings.effectiveAudioRoutingMode.value == "app"
                                }
                            } else {
                                null
                            }
                            val delegateProvider = usbProvider ?: defaultOutputProvider
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                setAudioOutputProvider(
                                    PostAmpAudioOutputProvider(
                                        delegate = delegateProvider,
                                        context = context,
                                        replayGainProcessorProvider = { getActiveReplayGainProcessor() },
                                        isBitPerfectActive = {
                                            appSettings.effectiveAudioRoutingMode.value == "app" ||
                                                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                                                    BitPerfectUsbAudioOutputProvider.activeStatus.value != null)
                                        }
                                    )
                                )
                            } else if (usbProvider != null) {
                                setAudioOutputProvider(usbProvider)
                            }
                        }
                }
                val baseSink = createConfiguredSink(floatOutputPref)
                val fallbackSink = if (floatOutputPref) createConfiguredSink(false) else null

                val coordinatorSink = RhythmAudioSinkCoordinator(
                    primarySink = baseSink,
                    fallbackSink = fallbackSink,
                    replayGainProcessor = replayGainProcessor,
                    isBitPerfectActive = {
                        appSettings.effectiveAudioRoutingMode.value == "app"
                    },
                    onTelemetryChanged = { _pipelineTelemetry.value = it }
                )
                // Why wrap RhythmAudioSinkCoordinator externally: separation operates on raw
                // decoded PCM before Rhythm's DSP chain, EQ/ViPER, float-to-16-bit fallback, and
                // PostAmp/Bit-Perfect output providers so downstream effects apply cleanly to the
                // separated mix and fallback stays transparent to the separation sink.
                return separationBinding?.wrapAudioSink(coordinatorSink) ?: coordinatorSink
            }

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>
            ) {
                if (appSettings.playbackPrefs.alacDecoderEnabled.value) {
                    out.add(org.nift4.alacdecoder.AlacRenderer(eventHandler, eventListener, audioSink))
                }
                super.buildAudioRenderers(
                    context,
                    extensionRendererMode,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    audioSink,
                    eventHandler,
                    eventListener,
                    out
                )
            }
        }.apply {
            val extensionMode = if (appSettings.decoderExtensionsEnabled.value) {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            } else {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
            }
            setExtensionRendererMode(extensionMode)
            setMediaCodecSelector(mediaCodecSelector)
        }

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val mediaSourceFactory = RhythmMediaDataSourceFactory.createMediaSourceFactory(appContext)

        val defaultParams = TrackSelectionParameters.DEFAULT
        val trackSelectionParameters = buildTrackSelectionParameters(defaultParams, appSettings)

        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory)
            .setSeekBackIncrementMs(10_000L)
            .setSeekForwardIncrementMs(10_000L)
            .apply {
                separationBinding?.let { binding ->
                    // Why a per-player TrackSelector: snoops encoded headers (such as OpusHead)
                    // before decoding and arms paused zero-offset refills for this deck only.
                    setTrackSelector(binding.createTrackSelector(appContext))
                }
            }
            .build().apply {
                setShuffleOrder(RhythmShuffleOrder(0))
                this.trackSelectionParameters = trackSelectionParameters
                setAudioAttributes(audioAttributes, handleAudioFocus)
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NONE)
                setSkipSilenceEnabled(if (isBitPerfectRouting) false else appSettings.skipSilenceEnabled.value)
                setSeekParameters(SeekParameters.EXACT)
                playWhenReady = false
                preferredAudioDevice?.let { dev ->
                    try { setPreferredAudioDevice(dev) } catch (e: Exception) { Log.w(TAG, "Failed to apply preferred device", e) }
                }
            }
        // Attach so the coordinator observes pause/seekable refill eligibility and audio-route monitoring.
        separationBinding?.attachPlayer(player)

        if (replayGainProcessor != null) {
            player.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    val currentMediaId = player.currentMediaItem?.mediaId
                    val format = tracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO)
                    if (format != null) {
                        val info = ReplayGainUtil.parse(format)
                        if (currentMediaId != null) {
                            ReplayGainCache.put(currentMediaId, info)
                        }
                        replayGainProcessor.setRootFormat(format)
                    }
                }
            })
        }

        return player
    }

    fun setPauseAtEndOfMediaItems(shouldPause: Boolean) {
        playerA.pauseAtEndOfMediaItems = shouldPause
    }

    /**
     * Enables or disables gapless playback.
     * When enabled, uses ExoPlayer's native gapless mechanism.
     */
    fun setGaplessPlayback(enabled: Boolean) {
        if (::playerA.isInitialized) {
            playerA.pauseAtEndOfMediaItems = !enabled
        }
        if (::playerB.isInitialized) {
            playerB.pauseAtEndOfMediaItems = !enabled
        }
        Log.d(TAG, "Gapless playback ${if (enabled) "enabled" else "disabled"}")
    }

    fun setSkipSilenceEnabled(enabled: Boolean) {
        if (::playerA.isInitialized) {
            playerA.skipSilenceEnabled = enabled
        }
        if (::playerB.isInitialized) {
            playerB.skipSilenceEnabled = enabled
        }
        Log.d(TAG, "Skip silence ${if (enabled) "enabled" else "disabled"}")
    }

    /**
     * Pre-buffers the next track on Player B.
     * Sets volume to 0 and pauses, ready for the crossfade transition.
     *
     * When [fullQueue] is supplied, sets the complete queue on Player B with [targetIndex]
     * so Player B has 100% of the queue context in advance, eliminating timeline manipulation
     * latency during the transition and preventing history loss on interruption.
     */
    fun prepareNext(
        mediaItem: MediaItem,
        targetIndex: Int = 0,
        fullQueue: List<MediaItem>? = null,
        shuffleIndices: IntArray? = null,
        startPositionMs: Long = 0L,
        requiresTempoSync: Boolean = false
    ) {
        try {
            Log.d(TAG, "prepareNext called for ${mediaItem.mediaId} (targetIndex=$targetIndex, queueSize=${fullQueue?.size ?: 1})")
            // Rebuild the silent standby deck ahead of priming when Automix tempo sync (or returning
            // from one) requires flipping float output, avoiding any glitch on the active deck.
            syncStandbyFloatOutputConfiguration(force16BitForTempoSync = requiresTempoSync)
            ReplayGainCache.get(mediaItem.mediaId)?.let { cachedInfo ->
                playerBReplayGain.setTags(cachedInfo)
            }
            playerB.stop()
            playerB.clearMediaItems()
            playerB.playWhenReady = false

            if (!fullQueue.isNullOrEmpty() && targetIndex in fullQueue.indices) {
                playerB.setMediaItems(fullQueue, targetIndex, if (startPositionMs > 0) startPositionMs else 0L)
                if (shuffleIndices != null && shuffleIndices.size == fullQueue.size) {
                    playerB.setShuffleOrder(RhythmShuffleOrder(shuffleIndices))
                }
            } else {
                val preloaded = preloadController?.getPreloadedMediaSource(mediaItem)
                if (preloaded != null) {
                    playerB.setMediaSource(preloaded, startPositionMs.coerceAtLeast(0L))
                } else {
                    playerB.setMediaItem(mediaItem)
                    if (startPositionMs > 0) {
                        playerB.seekTo(startPositionMs)
                    } else {
                        playerB.seekTo(0)
                    }
                }
            }

            if (::playerA.isInitialized) {
                playerB.playbackParameters = playerA.playbackParameters
                playerB.repeatMode = playerA.repeatMode
                playerB.shuffleModeEnabled = playerA.shuffleModeEnabled
            }
            pendingTargetIndex = targetIndex
            playerB.prepare()
            playerB.volume = 0f
            playerB.pause()
            Log.d(TAG, "Player B prepared, paused, volume=0")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare next player", e)
        }
    }

    /**
     * Extracts the active shuffle sequence of window indices from [player].
     */
    fun extractShuffleIndices(player: Player = masterPlayer): IntArray? {
        if (!player.shuffleModeEnabled || player.mediaItemCount <= 0) return null
        val count = player.mediaItemCount
        val shuffledIndices = IntArray(count)
        val timeline = player.currentTimeline
        var idx = 0
        var windowIndex = timeline.getFirstWindowIndex(true)
        val visited = BooleanArray(count)
        while (windowIndex != C.INDEX_UNSET && windowIndex in visited.indices && !visited[windowIndex] && idx < count) {
            shuffledIndices[idx++] = windowIndex
            visited[windowIndex] = true
            windowIndex = timeline.getNextWindowIndex(windowIndex, Player.REPEAT_MODE_OFF, true)
        }
        return if (idx == count) shuffledIndices else null
    }

    /**
     * Instantly finishes any active transition, snapping Player A to full volume
     * and stopping Player B cleanly. Used when the user seeks or manually skips during a transition.
     */
    @Synchronized
    fun snapCompleteTransition() {
        if (!transitionRunning) return
        Log.d(TAG, "snapCompleteTransition: force-completing active transition")
        lastTransitionEndReason = TransitionEndReason.COMPLETED
        transitionRunning = false
        _transitionRunningFlow.value = false
        transitionJob?.cancel()
        resetTransitionDspState()
        if (::playerB.isInitialized) {
            playerB.setWakeMode(C.WAKE_MODE_NONE)
            playerB.volume = 0f
            playerB.stop()
            playerB.clearMediaItems()
        }
        if (::playerA.isInitialized) {
            playerA.volume = userVolume
            setPauseAtEndOfMediaItems(false)
        }
    }

    private fun resetTransitionDspState() {
        playerADeckEq?.resetCutImmediately()
        playerBDeckEq?.resetCutImmediately()
        preTempoSyncPlaybackParameters?.let { previous ->
            if (::playerA.isInitialized) {
                playerA.playbackParameters = previous
            }
        }
        preTempoSyncPlaybackParameters = null
        internalTempoSyncActive = false
        outgoingDeckFinished = false
    }

    /**
     * Cancels any pending transition and resets Player B.
     */
    fun cancelNext() {
        transitionJob?.cancel()
        val wasTransitioning = transitionRunning
        if (wasTransitioning) {
            lastTransitionEndReason = TransitionEndReason.CANCELLED
        }
        transitionRunning = false
        _transitionRunningFlow.value = false
        resetTransitionDspState()
        if (::playerB.isInitialized && playerB.mediaItemCount > 0) {
            Log.d(TAG, "Cancelling next player")
            playerB.setWakeMode(C.WAKE_MODE_NONE)
            playerB.stop()
            playerB.clearMediaItems()
        }
        if (::playerA.isInitialized) {
            if (wasTransitioning) {
                playerA.volume = userVolume
            }
            setPauseAtEndOfMediaItems(false)
        }
    }

    /**
     * Performs the crossfade transition using the given settings.
     */
    @Synchronized
    fun performTransition(settings: TransitionSettings) {
        if (isTransitionRunning()) {
            Log.w(TAG, "Ignoring duplicate transition request; a transition is already active.")
            return
        }

        transitionRunning = true
        _transitionRunningFlow.value = true
        PlaybackDiagnosticsLog.recordEvent("engine transition start manual=${settings.isManualSkip}")
        transitionJob = scope.launch {
            var usedTempoSync = false
            var endReason = TransitionEndReason.COMPLETED
            try {
                endReason = performOverlapTransition(settings, onTempoSyncApplied = { usedTempoSync = true })
            } catch (_: CancellationException) {
                endReason = TransitionEndReason.CANCELLED
                Log.d(TAG, "Transition cancelled before completion.")
                PlaybackDiagnosticsLog.recordEvent("engine transition cancelled")
            } catch (e: Exception) {
                endReason = TransitionEndReason.ERROR
                Log.e(TAG, "Error performing transition", e)
                PlaybackDiagnosticsLog.recordTransitionError(
                    context = appContext,
                    appSettings = AppSettings.getInstance(appContext),
                    error = e,
                    player = if (::playerA.isInitialized) playerA else null,
                    engine = captureDiagnosticSnapshot(),
                    transitionSummary = settings.toString()
                )
                resetTransitionDspState()
                playerA.volume = userVolume
                setPauseAtEndOfMediaItems(false)
                playerB.stop()
            } finally {
                val currentJob = coroutineContext[Job]
                // Guard against a cancelled transition's finally clearing state or running a
                // deferred float-output sync after a newer transition replaces transitionJob.
                if (transitionJob === currentJob) {
                    // Publish endReason before flipping _transitionRunningFlow so observers waking
                    // on `transitionRunningFlow.first { !it }` always see the terminal outcome.
                    lastTransitionEndReason = endReason
                    transitionRunning = false
                    _transitionRunningFlow.value = false
                    transitionJob = null
                    PlaybackDiagnosticsLog.recordEvent("engine transition end reason=$endReason tempoSync=$usedTempoSync")
                    handleTransitionEnded(usedTempoSync)
                }
            }
        }
    }

    /**
     * Core crossfade logic:
     * 1. Uses pre-buffered Player B with full queue context for zero-latency start
     * 2. Swaps player references and updates MediaSession / effects
     * 3. Runs an equal-power or configured shaped curve fade loop
     * 4. Pauses and resumes both players synchronously if user pauses during transition
     * 5. Releases outgoing player and resets it fresh for subsequent transitions
     */
    private suspend fun performOverlapTransition(
        settings: TransitionSettings,
        onTempoSyncApplied: () -> Unit = {}
    ): TransitionEndReason {
        if (playerB.mediaItemCount == 0) {
            playerA.volume = userVolume
            setPauseAtEndOfMediaItems(false)
            return TransitionEndReason.ABORTED_INCOMING_UNREADY
        }

        val outgoingPlayer = playerA
        val incomingPlayer = playerB
        val targetVolume = userVolume

        val outgoingMediaItemCount = outgoingPlayer.mediaItemCount
        val currentOutgoingIndex = outgoingPlayer.currentMediaItemIndex
            .takeIf { it in 0 until outgoingMediaItemCount }
            ?: 0

        val incomingMediaId = incomingPlayer.currentMediaItem?.mediaId
        val isSelfTransition = outgoingPlayer.currentMediaItem?.mediaId == incomingMediaId
        if (incomingPlayer.mediaItemCount <= 1 && outgoingMediaItemCount > 1) {
            val fullQueue = (0 until outgoingMediaItemCount).map { outgoingPlayer.getMediaItemAt(it) }
            val incomingQueueIndex = when {
                isSelfTransition -> currentOutgoingIndex
                pendingTargetIndex in 0 until outgoingMediaItemCount -> pendingTargetIndex
                else -> currentOutgoingIndex
            }
            incomingPlayer.setMediaItems(fullQueue, incomingQueueIndex, 0L)
            if (outgoingPlayer.shuffleModeEnabled) {
                extractShuffleIndices(outgoingPlayer)?.let { indices ->
                    incomingPlayer.setShuffleOrder(RhythmShuffleOrder(indices))
                }
            }
        }

        incomingPlayer.repeatMode = outgoingPlayer.repeatMode
        incomingPlayer.shuffleModeEnabled = outgoingPlayer.shuffleModeEnabled
        incomingPlayer.playbackParameters = outgoingPlayer.playbackParameters

        outgoingDeckFinished = false
        val outgoingWatch = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    outgoingDeckFinished = true
                    outgoingPlayer.volume = 0f
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                    outgoingDeckFinished = true
                    outgoingPlayer.volume = 0f
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (outgoingPlayer.mediaItemCount > 0 && outgoingPlayer.currentMediaItemIndex != currentOutgoingIndex) {
                    outgoingDeckFinished = true
                    outgoingPlayer.volume = 0f
                }
            }
        }
        outgoingPlayer.addListener(outgoingWatch)

        incomingPlayer.volume = 0f
        incomingPlayer.pauseAtEndOfMediaItems = false
        if (incomingPlayer.playbackState == Player.STATE_IDLE) {
            incomingPlayer.prepare()
        }
        incomingPlayer.playWhenReady = true
        incomingPlayer.play()

        var readinessChecks = 0
        val maxReadinessChecks = if (settings.isManualSkip) 16 else 60
        while (
            !outgoingDeckFinished &&
            readinessChecks < maxReadinessChecks &&
            // Exit immediately if the standby deck already hit a fatal prepare error or zero-length
            // EOF instead of burning the full 1.2 s readiness wait before aborting.
            incomingPlayer.playerError == null &&
            incomingPlayer.playbackState != Player.STATE_ENDED &&
            (incomingPlayer.playbackState == Player.STATE_BUFFERING || !incomingPlayer.isPlaying) &&
            outgoingPlayer.playWhenReady
        ) {
            delay(20)
            readinessChecks++
        }

        val userPausedDuringPriming = !outgoingPlayer.playWhenReady && !outgoingDeckFinished
        val incomingPrimed = incomingPlayer.playerError == null &&
            incomingPlayer.playbackState == Player.STATE_READY &&
            incomingPlayer.playWhenReady
        if (userPausedDuringPriming || (!incomingPrimed && !settings.isManualSkip)) {
            val abortReason = if (userPausedDuringPriming) {
                TransitionEndReason.ABORTED_USER_PAUSED
            } else {
                TransitionEndReason.ABORTED_INCOMING_UNREADY
            }
            val incomingErrorName = incomingPlayer.playerError?.errorCodeName
            Log.d(
                TAG,
                "Aborting transition before swap (reason=$abortReason, userPaused=$userPausedDuringPriming, " +
                    "primed=$incomingPrimed, state=${incomingPlayer.playbackState}, error=$incomingErrorName)"
            )
            PlaybackDiagnosticsLog.recordEvent(
                "engine transition abort reason=$abortReason state=${incomingPlayer.playbackState} error=$incomingErrorName"
            )
            incomingPlayer.playWhenReady = false
            incomingPlayer.pause()
            incomingPlayer.volume = 0f
            incomingPlayer.stop()
            incomingPlayer.clearMediaItems()
            playerADeckEq?.resetCutImmediately()
            playerBDeckEq?.resetCutImmediately()
            outgoingPlayer.removeListener(outgoingWatch)
            outgoingDeckFinished = false
            playerB.pauseAtEndOfMediaItems = false
            playerA.volume = userVolume
            return abortReason
        }

        outgoingPlayer.removeListener(masterPlayerListener)

        val outgoingReplayGain = playerAReplayGain
        val incomingReplayGain = playerBReplayGain
        val outgoingBassBoost = playerABassBoost
        val incomingBassBoost = playerBBassBoost
        val outgoingSpatial = playerASpatialization
        val incomingSpatial = playerBSpatialization
        val outgoingMono = playerAMono
        val incomingMono = playerBMono
        val outgoingViper = playerAViper
        val incomingViper = playerBViper
        val outgoingPeq = playerAParametricEq
        val incomingPeq = playerBParametricEq
        val outgoingDownmix = playerADownmix
        val incomingDownmix = playerBDownmix
        val outgoingRateCap = playerASampleRateCap
        val incomingRateCap = playerBSampleRateCap
        val outgoingDeckEq = playerADeckEq
        val incomingDeckEq = playerBDeckEq
        val outgoingHapticsTap = playerAHapticsTap
        val incomingHapticsTap = playerBHapticsTap
        val outgoingSeparationBinding = playerASeparationBinding
        val incomingSeparationBinding = playerBSeparationBinding
        val outgoingFloatOutput = playerAFloatOutput
        val incomingFloatOutput = playerBFloatOutput
        playerA = incomingPlayer
        playerB = outgoingPlayer
        playerASeparationBinding = incomingSeparationBinding
        playerBSeparationBinding = outgoingSeparationBinding
        playerAFloatOutput = incomingFloatOutput
        playerBFloatOutput = outgoingFloatOutput
        PlaybackDiagnosticsLog.recordEvent(
            "engine decksSwapped floatA=$playerAFloatOutput floatB=$playerBFloatOutput"
        )
        playerAReplayGain = incomingReplayGain
        playerBReplayGain = outgoingReplayGain
        playerABassBoost = incomingBassBoost
        playerBBassBoost = outgoingBassBoost
        playerASpatialization = incomingSpatial
        playerBSpatialization = outgoingSpatial
        playerAMono = incomingMono
        playerBMono = outgoingMono
        playerAViper = incomingViper
        playerBViper = outgoingViper
        playerAParametricEq = incomingPeq
        playerBParametricEq = outgoingPeq
        playerADownmix = incomingDownmix
        playerBDownmix = outgoingDownmix
        playerASampleRateCap = incomingRateCap
        playerBSampleRateCap = outgoingRateCap
        playerADeckEq = incomingDeckEq
        playerBDeckEq = outgoingDeckEq
        playerAHapticsTap = incomingHapticsTap
        playerBHapticsTap = outgoingHapticsTap
        activeReplayGainProcessor = incomingReplayGain
        // Why promote right at swap: the incoming deck now owns foreground session phase,
        // performance load reporting, and deferred unsupported-track banners while the outgoing
        // deck continues fading out as a secondary binding.
        incomingSeparationBinding?.markAsPrimary()

        // Sync ReplayGain formats for the incoming player
        val mediaIdToSync = playerA.currentMediaItem?.mediaId ?: incomingMediaId
        val cachedTags = ReplayGainCache.get(mediaIdToSync)
        if (cachedTags != null) {
            incomingReplayGain.setTags(cachedTags)
        } else {
            val tracks = playerA.currentTracks
            val format = tracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO)
            if (format != null) {
                val info = ReplayGainUtil.parse(format)
                if (mediaIdToSync != null) {
                    ReplayGainCache.put(mediaIdToSync, info)
                }
                incomingReplayGain.setRootFormat(format)
            }
        }

        playerA.pauseAtEndOfMediaItems = false

        playerA.addListener(masterPlayerListener)
        _playWhenReadyFlow.value = playerA.playWhenReady
        playerA.setWakeMode(if (playerA.playWhenReady) C.WAKE_MODE_LOCAL else C.WAKE_MODE_NONE)
        playerB.setWakeMode(C.WAKE_MODE_NONE)
        if (playerA.playWhenReady) {
            requestAudioFocus()
        }

        onPlayerSwappedListeners.forEach { it(playerA) }

        _activeAudioSessionId.value = playerA.audioSessionId

        val swappedFormat = playerA.audioFormat ?: playerA.currentTracks.getFirstSelectedTrackFormatByType(C.TRACK_TYPE_AUDIO)
        val swappedDecoder = telemetryTracker.getDecoderName(playerA)
        if (swappedFormat != null) {
            _currentEngineFormat.value = EngineAudioFormat(swappedFormat, swappedDecoder)
        }

        val isFading = playerA.playWhenReady && playerA.playbackState != Player.STATE_ENDED

        if (isFading) {
            playerA.volume = 0f
            playerB.volume = if (outgoingDeckFinished) 0f else targetVolume
            if (!playerB.isPlaying && playerB.playbackState == Player.STATE_READY && !outgoingDeckFinished) {
                playerB.play()
            }
            playerA.play()
        }

        try {
            if (isFading) {
                val configuredDuration = settings.durationMs.toLong().coerceAtLeast(500L)
                val speed = playerA.playbackParameters.speed.coerceAtLeast(0.25f)
                val remainingAudioMedia = if (playerB.duration > 0 && playerB.currentPosition >= 0) {
                    (playerB.duration - playerB.currentPosition).coerceAtLeast(500L)
                } else {
                    configuredDuration
                }
                val fadeDuration = TransitionSchedulingPolicy.computeFadeWallDurationMs(
                    configuredMediaMs = configuredDuration,
                    outgoingRemainingMediaMs = remainingAudioMedia,
                    incomingDurationMediaMs = if (isSelfTransition) -1L else playerA.duration,
                    speed = speed,
                    isManualSkip = settings.isManualSkip
                )

                val stepMs = 16L
                var elapsed = 0L
                val useBassSwap = settings.useBassSwap
                var bassSwapped = false
                val basePlaybackParams = playerA.playbackParameters
                val applyTempoSync = requiresTempoSync(settings)

                if (useBassSwap) {
                    incomingDeckEq?.setBassCut(true)
                    outgoingDeckEq?.resetCutImmediately()
                }
                if (applyTempoSync) {
                    onTempoSyncApplied()
                    preTempoSyncPlaybackParameters = basePlaybackParams
                    internalTempoSyncActive = true
                    playerA.playbackParameters = PlaybackParameters(
                        (basePlaybackParams.speed * settings.tempoRatio).coerceIn(0.25f, 3.0f),
                        basePlaybackParams.pitch
                    )
                }

                while (elapsed <= fadeDuration && transitionRunning) {
                    while (!playerA.playWhenReady && transitionRunning) {
                        if (playerB.playWhenReady && !outgoingDeckFinished) {
                            playerB.playWhenReady = false
                        }
                        _playWhenReadyFlow.value = false
                        combine(_playWhenReadyFlow, _transitionRunningFlow) { pwr, running ->
                            pwr || !running
                        }.first { it }
                    }
                    if (
                        playerA.playWhenReady &&
                        !playerB.playWhenReady &&
                        !outgoingDeckFinished &&
                        playerB.playbackState != Player.STATE_ENDED
                    ) {
                        playerB.playWhenReady = true
                    }

                    if (!transitionRunning) break

                    val progress = (elapsed.toFloat() / fadeDuration).coerceIn(0f, 1f)
                    if (useBassSwap && !bassSwapped && progress >= 0.48f) {
                        outgoingDeckEq?.setBassCut(true)
                        incomingDeckEq?.setBassCut(false)
                        bassSwapped = true
                    }
                    if (applyTempoSync && progress >= 0.5f) {
                        val relaxT = ((progress - 0.5f) * 2f).coerceIn(0f, 1f)
                        val blendedRatio = settings.tempoRatio + (1.0f - settings.tempoRatio) * relaxT
                        playerA.playbackParameters = PlaybackParameters(
                            (basePlaybackParams.speed * blendedRatio).coerceIn(0.25f, 3.0f),
                            basePlaybackParams.pitch
                        )
                    }
                    val volIn = calculateVolumeIn(progress, settings.curveIn) * targetVolume
                    val volOut = calculateVolumeOut(progress, settings.curveOut) * targetVolume

                    playerA.volume = volIn.coerceIn(0f, targetVolume)
                    playerB.volume = if (outgoingDeckFinished) 0f else volOut.coerceIn(0f, targetVolume)

                    if (playerA.playbackState == Player.STATE_ENDED) {
                        break
                    }

                    delay(stepMs)
                    elapsed += stepMs
                }
            } else {
                playerA.volume = targetVolume
                if (playerA.playbackState == Player.STATE_READY && playerA.playWhenReady) {
                    playerA.play()
                }
            }
        } finally {
            outgoingDeckEq?.resetCutImmediately()
            incomingDeckEq?.resetCutImmediately()
            preTempoSyncPlaybackParameters?.let { previous ->
                if (::playerA.isInitialized) {
                    playerA.playbackParameters = previous
                }
            }
            preTempoSyncPlaybackParameters = null
            internalTempoSyncActive = false
            outgoingDeckFinished = false
            outgoingPlayer.removeListener(outgoingWatch)

            playerB.volume = 0f
            playerA.volume = targetVolume

            playerB.pause()
            playerB.stop()
            playerB.clearMediaItems()

            try {
                if (!playerB.currentTimeline.isEmpty) {
                    playerB.seekTo(0)
                }
                playerB.playbackParameters = playerA.playbackParameters
            } catch (e: Exception) {
                Log.w(TAG, "Failed to reset playerB standby parameters, falling back to clean rebuild", e)
                // Close the binding before release() so listeners detach synchronously on the main looper.
                playerBSeparationBinding?.close()
                playerBSeparationBinding = null
                try {
                    detachAnalyticsListener(playerB)
                    playerB.release()
                } catch (_: Exception) {}
                val otherReplayGain = if (incomingReplayGain === playerAReplayGain) playerBReplayGain else playerAReplayGain
                val otherBassBoost = if (incomingReplayGain === playerAReplayGain) playerBBassBoost else playerABassBoost
                val otherSpatial = if (incomingReplayGain === playerAReplayGain) playerBSpatialization else playerASpatialization
                val otherMono = if (incomingReplayGain === playerAReplayGain) playerBMono else playerAMono
                val otherViper = if (incomingReplayGain === playerAReplayGain) playerBViper else playerAViper
                val otherPeq = if (incomingReplayGain === playerAReplayGain) playerBParametricEq else playerAParametricEq
                val otherDownmix = if (incomingReplayGain === playerAReplayGain) playerBDownmix else playerADownmix
                val otherRateCap = if (incomingReplayGain === playerAReplayGain) playerBSampleRateCap else playerASampleRateCap
                val otherDeckEq = if (incomingReplayGain === playerAReplayGain) playerBDeckEq else playerADeckEq
                val otherHapticsTap = if (incomingReplayGain === playerAReplayGain) playerBHapticsTap else playerAHapticsTap
                val rebuiltBindingB = separationHooks?.createBinding(isPrimary = false)
                val rebuiltFloatOutputB = resolveFloatOutputPref(AppSettings.getInstance(appContext))
                playerB = try {
                    buildPlayer(
                        handleAudioFocus = false,
                        bassProcessor = otherBassBoost,
                        spatialProcessor = otherSpatial,
                        monoProcessor = otherMono,
                        replayGainProcessor = otherReplayGain,
                        viperProcessor = otherViper,
                        parametricEqProcessor = otherPeq,
                        downmixProcessor = otherDownmix,
                        sampleRateCapProcessor = otherRateCap,
                        deckEqProcessor = otherDeckEq,
                        hapticsTapProcessor = otherHapticsTap,
                        separationBinding = rebuiltBindingB,
                        floatOutputPref = rebuiltFloatOutputB
                    ).apply {
                        playbackParameters = playerA.playbackParameters
                        attachAnalyticsListener(this)
                    }
                } catch (t: Throwable) {
                    // Close the uncommitted binding so it does not stay registered in the coordinator.
                    rebuiltBindingB?.close()
                    throw t
                }
                playerBSeparationBinding = rebuiltBindingB
                playerBFloatOutput = rebuiltFloatOutputB
            }
        }
        return TransitionEndReason.COMPLETED
    }

    fun getActiveReplayGainProcessor(): ReplayGainAudioProcessor? = activeReplayGainProcessor

    private fun applyReplayGainSettingsOnProcessor(processor: ReplayGainAudioProcessor, enabled: Boolean) {
        val appSettings = AppSettings.getInstance(appContext)
        val mode = if (enabled) {
            when (appSettings.replayGainMode.value) {
                1 -> ReplayGainUtil.Mode.Track
                2 -> ReplayGainUtil.Mode.Album
                else -> ReplayGainUtil.Mode.None
            }
        } else {
            ReplayGainUtil.Mode.None
        }
        processor.setMode(mode, false)
        processor.setReduceGain(appSettings.replayGainDrc.value) // clipping prevention (drc)
        processor.setRgGain(appSettings.replayGainPreamp.value.toInt()) // preamp in dB
        processor.setNonRgGain(appSettings.replayGainPreampUntagged.value.toInt()) // preamp in dB when no tag is present
    }

    fun applyReplayGainSettings(enabled: Boolean) {
        if (::playerAReplayGain.isInitialized) {
            applyReplayGainSettingsOnProcessor(playerAReplayGain, enabled)
        }
        if (::playerBReplayGain.isInitialized) {
            applyReplayGainSettingsOnProcessor(playerBReplayGain, enabled)
        }
        Log.d(TAG, "Replay Gain settings applied on both player processors: enabled=$enabled")
        updateTrackSelectionParameters()
    }

    private fun buildTrackSelectionParameters(
        baseParameters: TrackSelectionParameters,
        appSettings: AppSettings
    ): TrackSelectionParameters {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return baseParameters
        }

        // Software audio effects, crossfade, and variable playback rates are incompatible
        // with hardware audio offload. If any of them is active, offload must be disabled
        // to prevent conflicts or pitch/resampling distortions on buggy OEM DSP implementations.
        val isCrossfadeEnabled = appSettings.crossfade.value
        val isEqualizerEnabled = appSettings.equalizerEnabled.value
        val isReplayGainEnabled = appSettings.replayGain.value
        val isBassBoostEnabled = appSettings.bassBoostEnabled.value
        val isVirtualizerEnabled = appSettings.virtualizerEnabled.value
        val isMonoAudioEnabled = appSettings.monoAudioEnabled.value
        val isPlaybackRateModified =
            kotlin.math.abs(appSettings.playbackSpeed.value - 1f) > 0.001f ||
            kotlin.math.abs(appSettings.playbackPitch.value - 1f) > 0.001f

        val isSkipSilenceEnabled = appSettings.skipSilenceEnabled.value
        val isViperActive = viperProcessor?.isEnabled() ?: (
            appSettings.effectiveAudioRoutingMode.value != "app" &&
                try {
                    chromahub.rhythm.app.infrastructure.audio.viper.ViperSettingsRepository
                        .getInstance(appContext).configFlow.value.masterEnabled
                } catch (_: Exception) { false }
        )

        val offloadFailedOnBuild = try {
            appSettings.prefs.getString(PREF_OFFLOAD_FAILED_FINGERPRINT, null) == Build.FINGERPRINT
        } catch (_: Exception) { false }
        val isBitPerfectRouting = appSettings.effectiveAudioRoutingMode.value == "app"

        val isOffloadSupported = !isBitPerfectRouting &&
            !isOffloadDisabledByFailure &&
            !offloadFailedOnBuild &&
            appSettings.isAudioOffloadActive.value &&
            (!isCrossfadeEnabled && !isEqualizerEnabled && !isReplayGainEnabled &&
             !isBassBoostEnabled && !isVirtualizerEnabled && !isMonoAudioEnabled &&
             !isPlaybackRateModified && !isSkipSilenceEnabled && !isViperActive)
        val previousOffloadRequested = lastOffloadRequested
        lastOffloadRequested = isOffloadSupported
        if (previousOffloadRequested != isOffloadSupported) {
            PlaybackDiagnosticsLog.recordEvent(
                "engine offloadRequested=$isOffloadSupported " +
                    "active=${appSettings.isAudioOffloadActive.value} " +
                    "disabledByFailure=$isOffloadDisabledByFailure"
            )
        }

        val audioOffloadPreferences = TrackSelectionParameters.AudioOffloadPreferences.Builder()
            .setAudioOffloadMode(
                if (isOffloadSupported) {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                } else {
                    TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                }
            )
            .setIsSpeedChangeSupportRequired(isPlaybackRateModified)
            .setIsGaplessSupportRequired(true)
            .build()

        return baseParameters.buildUpon()
            .setAudioOffloadPreferences(audioOffloadPreferences)
            .build()
    }

    fun updatePlaybackParameters() {
        if (!::playerA.isInitialized || !::playerB.isInitialized) return
        if (internalTempoSyncActive) return
        val params = computeTargetPlaybackParameters(AppSettings.getInstance(appContext))
        if (playerA.playbackParameters != params) {
            playerA.playbackParameters = params
            Log.d(TAG, "Applied playback parameters on playerA: speed=${params.speed}, pitch=${params.pitch}")
        }
        if (playerB.playbackParameters != params) {
            playerB.playbackParameters = params
            Log.d(TAG, "Applied playback parameters on playerB: speed=${params.speed}, pitch=${params.pitch}")
        }
    }

    fun updateTrackSelectionParameters() {
        scope.launch(Dispatchers.Main) {
            if (!::playerA.isInitialized || !::playerB.isInitialized) return@launch
            if (internalTempoSyncActive) return@launch
            val appSettings = AppSettings.getInstance(appContext)
            val paramsA = buildTrackSelectionParameters(playerA.trackSelectionParameters, appSettings)
            val paramsB = buildTrackSelectionParameters(playerB.trackSelectionParameters, appSettings)
            if (playerA.trackSelectionParameters != paramsA) {
                playerA.trackSelectionParameters = paramsA
            }
            if (playerB.trackSelectionParameters != paramsB) {
                playerB.trackSelectionParameters = paramsB
            }
            Log.d(TAG, "Updated track selection parameters: offloadActive=${appSettings.isAudioOffloadActive.value}, crossfadeEnabled=${appSettings.crossfade.value}, eqEnabled=${appSettings.equalizerEnabled.value}, viperActive=${viperProcessor?.isEnabled() == true}, bassEnabled=${appSettings.bassBoostEnabled.value}, virtualizerEnabled=${appSettings.virtualizerEnabled.value}, monoAudioEnabled=${appSettings.monoAudioEnabled.value}, speed=${appSettings.playbackSpeed.value}, pitch=${appSettings.playbackPitch.value}")
        }
    }

    fun release() {
        setPauseAtEndOfMediaItems(false)
        transitionJob?.cancel()
        // Cancel the engine scope so long-running StateFlow collections
        // (e.g. appSettings.bassBoostEnabled) don't keep this engine alive.
        scope.cancel()
        onPlayerSwappedListeners.clear()
        abandonAudioFocus()
        // Close bindings before releasing players so listeners detach synchronously on the main looper.
        closeSeparationBindings()
        if (::playerA.isInitialized) {
            detachAnalyticsListener(playerA)
            playerA.removeListener(masterPlayerListener)
            playerA.release()
        }
        if (::playerB.isInitialized) {
            detachAnalyticsListener(playerB)
            playerB.release()
        }
        isReleased = true
        pendingFloatOutputSync = false
        pendingFloatOutputRestoreOnTrackChange = false
        // Detach child Viper processors after release so they are removed from parent.childProcessors.
        playerAViper?.setParent(null)
        playerBViper?.setParent(null)
        Log.d(TAG, "RhythmPlayerEngine released.")
    }

    fun getCurrentAudioFormat(): androidx.media3.common.Format? =
        _currentEngineFormat.value?.format ?: (masterPlayer as? ExoPlayer)?.audioFormat

    fun getCurrentDecoderName(): String =
        _currentEngineFormat.value?.decoderName.orEmpty()

    fun sampleStreamHealth(positionMs: Long, wallMs: Long, isPlaying: Boolean) {
        streamHealthTracker.sample(positionMs, wallMs, isPlaying)
    }

    fun resetStreamHealth() {
        streamHealthTracker.reset()
    }

    fun getStreamHealthSnapshot(): Pair<Double?, Long> =
        streamHealthTracker.driftPpm to streamHealthTracker.glitchCount

    fun captureDiagnosticSnapshot(): PlaybackDiagnosticsLog.EngineSnapshot =
        PlaybackDiagnosticsLog.buildEngineSnapshot(
            floatA = playerAFloatOutput,
            floatB = playerBFloatOutput,
            rebuilding = isRebuildingPlayers,
            transitionRunning = transitionRunning,
            outgoingFinished = outgoingDeckFinished,
            pendingFloatSync = pendingFloatOutputSync,
            offloadRequested = lastOffloadRequested,
            offloadDisabledByFailure = isOffloadDisabledByFailure,
            viperActive = viperProcessor?.isEnabled() == true,
            driftPpm = streamHealthTracker.driftPpm,
            glitches = streamHealthTracker.glitchCount,
            decoderName = getCurrentDecoderName(),
            format = if (::playerA.isInitialized) getCurrentAudioFormat() else _currentEngineFormat.value?.format,
            pipeline = _pipelineTelemetry.value
        )

    fun handleOffloadErrorIfApplicable(error: androidx.media3.common.PlaybackException): Boolean {
        if (!lastOffloadRequested || isOffloadDisabledByFailure) return false
        val isOffloadRelated = error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ||
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED ||
            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED
        if (!isOffloadRelated) return false
        isOffloadDisabledByFailure = true
        PlaybackDiagnosticsLog.recordEvent("engine offloadDisabledByFailure code=${error.errorCodeName}")
        try {
            AppSettings.getInstance(appContext).prefs.edit {
                putString(PREF_OFFLOAD_FAILED_FINGERPRINT, Build.FINGERPRINT)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist audio offload fallback fingerprint", e)
        }
        Log.w(TAG, "Audio offload failed (${error.errorCodeName}); falling back to standard PCM path")
        updateTrackSelectionParameters()
        return true
    }
}

data class EngineAudioFormat(
    val format: androidx.media3.common.Format,
    val decoderName: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Wraps Media3's [androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor] so non-16-bit
 * streams (24-bit, 32-bit, float) bypass cleanly without throws while explicitly forwarding every
 * Media3 [AudioProcessor] method, including Java interface default methods (`flush(StreamMetadata)`,
 * `getDurationAfterProcessorApplied`) omitted by Kotlin interface delegation.
 */
@OptIn(UnstableApi::class)
@Suppress("OVERRIDE_DEPRECATION")
internal class SafeSilenceSkippingAudioProcessor(
    private val delegate: androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
) : androidx.media3.common.audio.AudioProcessor {

    private var bypassNon16Bit = false

    override fun getDurationAfterProcessorApplied(durationUs: Long): Long =
        if (bypassNon16Bit) durationUs else delegate.getDurationAfterProcessorApplied(durationUs)

    override fun configure(
        inputAudioFormat: androidx.media3.common.audio.AudioProcessor.AudioFormat
    ): androidx.media3.common.audio.AudioProcessor.AudioFormat {
        return if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            bypassNon16Bit = false
            delegate.configure(inputAudioFormat)
        } else {
            bypassNon16Bit = true
            delegate.reset()
            androidx.media3.common.audio.AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun isActive(): Boolean = !bypassNon16Bit && delegate.isActive

    override fun queueInput(inputBuffer: java.nio.ByteBuffer) {
        if (!bypassNon16Bit) delegate.queueInput(inputBuffer)
    }

    override fun queueEndOfStream() {
        if (!bypassNon16Bit) delegate.queueEndOfStream()
    }

    override fun getOutput(): java.nio.ByteBuffer =
        if (bypassNon16Bit) androidx.media3.common.audio.AudioProcessor.EMPTY_BUFFER else delegate.output

    override fun isEnded(): Boolean = bypassNon16Bit || delegate.isEnded

    override fun flush() {
        delegate.flush(androidx.media3.common.audio.AudioProcessor.StreamMetadata.DEFAULT)
    }

    override fun flush(streamMetadata: androidx.media3.common.audio.AudioProcessor.StreamMetadata) {
        delegate.flush(streamMetadata)
    }

    override fun reset() {
        bypassNon16Bit = false
        delegate.reset()
    }
}

private fun androidx.media3.common.Tracks.getFirstSelectedTrackFormatByType(trackType: Int): androidx.media3.common.Format? {
    for (group in groups) {
        if (group.type == trackType && group.isSelected) {
            for (i in 0 until group.length) {
                if (group.isTrackSelected(i)) {
                    return group.getTrackFormat(i)
                }
            }
        }
    }
    return null
}
