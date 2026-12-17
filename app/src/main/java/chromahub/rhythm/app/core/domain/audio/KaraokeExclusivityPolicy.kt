/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.audio

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Pure Kotlin snapshot of persisted audio preferences plus in-memory Karaoke session occupancy.
 *
 * Raw preferences are never mutated when Karaoke overrides Bit-Perfect or Audio Offload so a
 * process kill, crash, or backup/restore cannot lose the user's saved audio configuration.
 */
data class KaraokeExclusivityInput(
    val rawAudioRoutingMode: String = AUDIO_ROUTING_DEFAULT,
    val rawAudioOffloadEnabled: Boolean = false,
    val batterySaverEnabled: Boolean = false,
    val batterySaverMode: String = BATTERY_SAVER_AUTO,
    val batterySaverEnableOffload: Boolean = true,
    val isKaraokeEnabled: Boolean = false,
    val isKaraokeSessionHoldingAudio: Boolean = false
)

/**
 * Derived runtime exclusivity state exposed to playback and UI consumers.
 *
 * Note: [isOffloadEnforcedByLiteMode] intentionally ignores Karaoke suppression so Lite Mode's
 * existing UI locks on unrelated DSP switches (EQ, Crossfade, ReplayGain, Mono, Skip Silence)
 * stay locked while Karaoke is active. Settings screens similarly read raw `audioRoutingMode` for
 * Bit-Perfect UI locks (Audio Offload, DSP switches, Labs output/haptics) so switches disabled by
 * Bit-Perfect do not unlock while Karaoke temporarily pauses Bit-Perfect.
 */
data class KaraokeExclusivityState(
    val isOffloadEnforcedByLiteMode: Boolean,
    val isOffloadEnforcedEffective: Boolean,
    val isAudioOffloadActive: Boolean,
    val isBatterySaverEnableOffloadEffective: Boolean,
    val effectiveAudioRoutingMode: String,
    val isBitPerfectEffective: Boolean,
    val isBitPerfectSuppressedByKaraoke: Boolean,
    val isAudioOffloadSuppressedByKaraoke: Boolean
)

/**
 * Explicit user-initiated action that preempts an active or grace-period Karaoke session.
 */
enum class KaraokePreemptReason {
    BIT_PERFECT,
    AUDIO_OFFLOAD,
    LITE_MODE_OFFLOAD
}

/**
 * Structured one-shot event rendered in Rhythm's top floating banner.
 */
sealed interface KaraokeBannerEvent {
    val isWarning: Boolean get() = false

    data object PausedBitPerfect : KaraokeBannerEvent
    data object PausedAudioOffload : KaraokeBannerEvent
    data object PausedLiteModeOffload : KaraokeBannerEvent

    data object PreemptedByBitPerfect : KaraokeBannerEvent
    data object PreemptedByAudioOffload : KaraokeBannerEvent
    data object PreemptedByLiteModeOffload : KaraokeBannerEvent

    data object UnsupportedFormat : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object UnsupportedPassthrough : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object UnsupportedAmbisonics : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object OverloadDisabled : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object ModelMissing : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object ModelInvalid : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object RuntimeUnavailable : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object InitFailed : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
    data object RuntimeFault : KaraokeBannerEvent {
        override val isWarning: Boolean = true
    }
}

/**
 * Result of updating Karaoke occupancy state from `(previousEnabled, previousHolding)` to the next
 * values under the current persisted preferences.
 */
data class KaraokeSessionTransition(
    val enabled: Boolean,
    val holdingAudio: Boolean,
    val banner: KaraokeBannerEvent?
)

/**
 * Pure decision returned when the user explicitly requests changing a mutually exclusive setting.
 */
data class KaraokePreemptDecision(
    val nextRawAudioRoutingMode: String? = null,
    val nextRawAudioOffloadEnabled: Boolean? = null,
    val nextBatterySaverEnabled: Boolean? = null,
    val nextBatterySaverMode: String? = null,
    val nextBatterySaverEnableOffload: Boolean? = null,
    val preemptReason: KaraokePreemptReason? = null,
    val banner: KaraokeBannerEvent? = null
) {
    val shouldForceDisableKaraoke: Boolean
        get() = preemptReason != null
}

const val AUDIO_ROUTING_DEFAULT: String = "default"
const val AUDIO_ROUTING_BIT_PERFECT: String = "app"
const val AUDIO_ROUTING_SYSTEM: String = "system"

const val BATTERY_SAVER_AUTO: String = "auto"
const val BATTERY_SAVER_MANUAL: String = "manual"

/**
 * Single-source-of-truth mutual exclusion policy between Karaoke (real-time source separation) and
 * Bit-Perfect USB routing, standard Audio Offload, and Lite Mode forced Audio Offload.
 */
object KaraokeExclusivityPolicy {

    fun isOffloadEnforcedByLiteMode(
        batterySaverEnabled: Boolean,
        batterySaverMode: String,
        batterySaverEnableOffload: Boolean
    ): Boolean {
        if (!batterySaverEnabled) return false
        return batterySaverMode == BATTERY_SAVER_AUTO ||
            (batterySaverMode == BATTERY_SAVER_MANUAL && batterySaverEnableOffload)
    }

    fun evaluate(input: KaraokeExclusivityInput): KaraokeExclusivityState {
        val liteModeEnforced = isOffloadEnforcedByLiteMode(
            batterySaverEnabled = input.batterySaverEnabled,
            batterySaverMode = input.batterySaverMode,
            batterySaverEnableOffload = input.batterySaverEnableOffload
        )
        val holding = input.isKaraokeEnabled || input.isKaraokeSessionHoldingAudio
        val rawBitPerfect = input.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT
        val rawAnyOffload = input.rawAudioOffloadEnabled || liteModeEnforced
        val effectiveRouting = if (rawBitPerfect && holding) {
            AUDIO_ROUTING_DEFAULT
        } else {
            input.rawAudioRoutingMode
        }
        return KaraokeExclusivityState(
            isOffloadEnforcedByLiteMode = liteModeEnforced,
            isOffloadEnforcedEffective = liteModeEnforced && !holding,
            isAudioOffloadActive = rawAnyOffload && !holding,
            isBatterySaverEnableOffloadEffective = input.batterySaverEnableOffload &&
                !(input.batterySaverEnabled && holding),
            effectiveAudioRoutingMode = effectiveRouting,
            isBitPerfectEffective = effectiveRouting == AUDIO_ROUTING_BIT_PERFECT,
            isBitPerfectSuppressedByKaraoke = rawBitPerfect && holding,
            isAudioOffloadSuppressedByKaraoke = rawAnyOffload && holding
        )
    }

    /**
     * Returns the pause banner for the single audio mode actually active before Karaoke takes over,
     * following Rhythm's runtime precedence (`Bit-Perfect > Lite Mode offload > Audio Offload`).
     *
     * Why report only the winning effective mode instead of every persisted `true` flag: selecting
     * Bit-Perfect leaves `audio_offload_enabled` untouched while disabling offload in the player
     * and graying it out in Playback settings, and Lite Mode locks the standalone offload switch
     * under "Always enabled in Lite Mode". All underlying flags remain suppressed in [evaluate] so
     * none can silently activate while Karaoke holds audio.
     */
    fun resolvePausedBanner(
        rawAudioRoutingMode: String,
        rawAudioOffloadEnabled: Boolean,
        isOffloadEnforcedByLiteMode: Boolean
    ): KaraokeBannerEvent? = when {
        rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT -> KaraokeBannerEvent.PausedBitPerfect
        isOffloadEnforcedByLiteMode -> KaraokeBannerEvent.PausedLiteModeOffload
        rawAudioOffloadEnabled -> KaraokeBannerEvent.PausedAudioOffload
        else -> null
    }

    /**
     * Evaluates a Karaoke occupancy transition. Only the `false -> true` transition of
     * `holdingAudio` emits a suppression banner; re-enabling within the 15 s grace window stays
     * quiet, and natural release after grace expiry restores excluded features silently.
     */
    fun onKaraokeStateChanged(
        current: KaraokeExclusivityInput,
        nextEnabled: Boolean,
        nextHoldingAudio: Boolean
    ): KaraokeSessionTransition {
        val wasHolding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        val nowHolding = nextEnabled || nextHoldingAudio
        val banner = if (!wasHolding && nowHolding) {
            resolvePausedBanner(
                rawAudioRoutingMode = current.rawAudioRoutingMode,
                rawAudioOffloadEnabled = current.rawAudioOffloadEnabled,
                isOffloadEnforcedByLiteMode = isOffloadEnforcedByLiteMode(
                    batterySaverEnabled = current.batterySaverEnabled,
                    batterySaverMode = current.batterySaverMode,
                    batterySaverEnableOffload = current.batterySaverEnableOffload
                )
            )
        } else {
            null
        }
        return KaraokeSessionTransition(
            enabled = nextEnabled,
            holdingAudio = nowHolding,
            banner = banner
        )
    }

    fun requestAudioRoutingMode(
        current: KaraokeExclusivityInput,
        targetMode: String
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        if (targetMode == AUDIO_ROUTING_BIT_PERFECT && holding) {
            return KaraokePreemptDecision(
                nextRawAudioRoutingMode = targetMode,
                preemptReason = KaraokePreemptReason.BIT_PERFECT,
                banner = if (current.isKaraokeEnabled) KaraokeBannerEvent.PreemptedByBitPerfect else null
            )
        }
        return KaraokePreemptDecision(nextRawAudioRoutingMode = targetMode)
    }

    fun requestAudioOffloadEnabled(
        current: KaraokeExclusivityInput,
        enable: Boolean
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        if (holding && current.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT) {
            // Audio Offload is shadowed and locked by Bit-Perfect; ignore shadowed requests (such
            // as inline Settings Search toggles) instead of preempting Karaoke or mutating it.
            return KaraokePreemptDecision()
        }
        if (!enable) {
            return KaraokePreemptDecision(nextRawAudioOffloadEnabled = false)
        }
        if (!holding) {
            return KaraokePreemptDecision(nextRawAudioOffloadEnabled = true)
        }
        val liteModeEnforced = isOffloadEnforcedByLiteMode(
            batterySaverEnabled = current.batterySaverEnabled,
            batterySaverMode = current.batterySaverMode,
            batterySaverEnableOffload = current.batterySaverEnableOffload
        )
        // If offload was only enforced by Lite Mode, avoid flipping the user's raw offload switch.
        if (!current.rawAudioOffloadEnabled && liteModeEnforced) {
            return KaraokePreemptDecision(
                preemptReason = KaraokePreemptReason.LITE_MODE_OFFLOAD,
                banner = if (current.isKaraokeEnabled) {
                    KaraokeBannerEvent.PreemptedByLiteModeOffload
                } else {
                    null
                }
            )
        }
        return KaraokePreemptDecision(
            nextRawAudioOffloadEnabled = true,
            preemptReason = KaraokePreemptReason.AUDIO_OFFLOAD,
            banner = if (current.isKaraokeEnabled) KaraokeBannerEvent.PreemptedByAudioOffload else null
        )
    }

    fun requestBatterySaverEnabled(
        current: KaraokeExclusivityInput,
        enable: Boolean
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        val rawBitPerfect = current.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT
        val willEnforce = enable && isOffloadEnforcedByLiteMode(
            batterySaverEnabled = true,
            batterySaverMode = current.batterySaverMode,
            batterySaverEnableOffload = current.batterySaverEnableOffload
        )
        // When Bit-Perfect is selected it already masks Lite Mode offload, so only save the raw
        // Lite Mode flag without preempting Karaoke (which would restore Bit-Perfect, not offload).
        if (holding && !rawBitPerfect && willEnforce) {
            return KaraokePreemptDecision(
                nextBatterySaverEnabled = true,
                preemptReason = KaraokePreemptReason.LITE_MODE_OFFLOAD,
                banner = if (current.isKaraokeEnabled) {
                    KaraokeBannerEvent.PreemptedByLiteModeOffload
                } else {
                    null
                }
            )
        }
        return KaraokePreemptDecision(nextBatterySaverEnabled = enable)
    }

    fun requestBatterySaverMode(
        current: KaraokeExclusivityInput,
        mode: String
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        val rawBitPerfect = current.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT
        val switchingToAutoWhileEnabled = current.batterySaverEnabled &&
            current.batterySaverMode != BATTERY_SAVER_AUTO &&
            mode == BATTERY_SAVER_AUTO
        if (holding && !rawBitPerfect && switchingToAutoWhileEnabled) {
            return KaraokePreemptDecision(
                nextBatterySaverMode = mode,
                preemptReason = KaraokePreemptReason.LITE_MODE_OFFLOAD,
                banner = if (current.isKaraokeEnabled) {
                    KaraokeBannerEvent.PreemptedByLiteModeOffload
                } else {
                    null
                }
            )
        }
        return KaraokePreemptDecision(nextBatterySaverMode = mode)
    }

    fun requestBatterySaverEnableOffload(
        current: KaraokeExclusivityInput,
        enable: Boolean
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        val rawBitPerfect = current.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT
        if (holding && !rawBitPerfect && enable && current.batterySaverEnabled) {
            return KaraokePreemptDecision(
                nextBatterySaverEnableOffload = true,
                preemptReason = KaraokePreemptReason.LITE_MODE_OFFLOAD,
                banner = if (current.isKaraokeEnabled) {
                    KaraokeBannerEvent.PreemptedByLiteModeOffload
                } else {
                    null
                }
            )
        }
        return KaraokePreemptDecision(nextBatterySaverEnableOffload = enable)
    }

    fun requestRestoreLiteModeOffload(
        current: KaraokeExclusivityInput
    ): KaraokePreemptDecision {
        val holding = current.isKaraokeEnabled || current.isKaraokeSessionHoldingAudio
        val rawBitPerfect = current.rawAudioRoutingMode == AUDIO_ROUTING_BIT_PERFECT
        val liteModeEnforced = isOffloadEnforcedByLiteMode(
            batterySaverEnabled = current.batterySaverEnabled,
            batterySaverMode = current.batterySaverMode,
            batterySaverEnableOffload = current.batterySaverEnableOffload
        )
        if (holding && !rawBitPerfect && liteModeEnforced) {
            return KaraokePreemptDecision(
                preemptReason = KaraokePreemptReason.LITE_MODE_OFFLOAD,
                banner = if (current.isKaraokeEnabled) {
                    KaraokeBannerEvent.PreemptedByLiteModeOffload
                } else {
                    null
                }
            )
        }
        return KaraokePreemptDecision()
    }
}

/**
 * Process-wide in-app banner bus shared between `AppSettings`, `MediaPlaybackService`, and
 * `MainActivity` (all running in the same process).
 */
object KaraokeBannerNotifier {
    private val _events = MutableSharedFlow<KaraokeBannerEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<KaraokeBannerEvent> = _events.asSharedFlow()

    fun post(event: KaraokeBannerEvent) {
        _events.tryEmit(event)
    }
}
