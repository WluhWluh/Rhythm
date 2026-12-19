/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coarse runtime phase displayed by the Karaoke settings screen.
 */
enum class KaraokeSessionPhase {
    IDLE,
    LOADING_MODEL,
    PREFILLING,
    RUNNING_WET,
    GRACE_UNITY,
    BYPASS_UNSUPPORTED,
    DEGRADED
}

enum class KaraokeUnsupportedReason {
    FORMAT_OR_CHANNEL_UNSUPPORTED,
    PASSTHROUGH_NO_PCM_FALLBACK,
    OPUS_AMBISONICS
}

sealed interface KaraokeLocalModelState {
    data object Missing : KaraokeLocalModelState

    data class Present(
        val byteSize: Long,
        val sha256: String,
        val matchesPinnedHash: Boolean = true
    ) : KaraokeLocalModelState
}

enum class KaraokeModelTransferSource {
    OFFICIAL,
    CUSTOM_URL,
    LOCAL_URI
}

enum class KaraokeModelTransferFailureReason {
    INVALID_URL,
    HTTPS_REQUIRED,
    HTTP_ERROR,
    FILE_TOO_LARGE,
    EMPTY_FILE,
    HTML_ERROR_PAGE,
    INCOMPLETE_DOWNLOAD,
    CHECKSUM_MISMATCH,
    UNABLE_TO_OPEN_FILE,
    OFFICIAL_SPEC_UNCONFIGURED,
    TRANSFER_FAILED
}

sealed interface KaraokeModelTransferState {
    data object Idle : KaraokeModelTransferState

    data class Transferring(
        val source: KaraokeModelTransferSource,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long? = null,
        val usingMirror: Boolean = false
    ) : KaraokeModelTransferState

    data class LastTransferFailed(
        val source: KaraokeModelTransferSource,
        val reason: KaraokeModelTransferFailureReason,
        val httpStatusCode: Int? = null
    ) : KaraokeModelTransferState
}

/**
 * Linear `(vocalGain, accompGain)` pair for bidirectional single-slider mixing.
 */
data class KaraokeMixGains(
    val vocalGain: Float,
    val accompGain: Float
)

/**
 * Matches `SourceSeparationMixCurve` from `media3-causal-separation` for UI labels and slider
 * normalization before the separation library module is attached.
 */
object KaraokeMixCurve {
    const val PURE_VOCAL_BLEND: Float = 0.0f
    const val DEFAULT_BLEND: Float = 0.5f
    const val PURE_ACCOMP_BLEND: Float = 1.0f

    fun sanitizeBlend(blend: Float): Float {
        if (!blend.isFinite()) return DEFAULT_BLEND
        return blend.coerceIn(PURE_VOCAL_BLEND, PURE_ACCOMP_BLEND)
    }

    fun gainsForBlend(blend: Float): KaraokeMixGains {
        val clamped = sanitizeBlend(blend)
        val vocalGain = if (clamped <= DEFAULT_BLEND) {
            1.0f
        } else {
            (2.0f * (1.0f - clamped)).coerceIn(0.0f, 1.0f)
        }
        val accompGain = if (clamped >= DEFAULT_BLEND) {
            1.0f
        } else {
            (2.0f * clamped).coerceIn(0.0f, 1.0f)
        }
        return KaraokeMixGains(vocalGain = vocalGain, accompGain = accompGain)
    }
}

/**
 * Official pinned release model metadata displayed in the Model section.
 */
object KaraokeModelSpec {
    const val MODEL_ID: String = "unified-200kT-p3-custom-fp16"
    const val RELEASE_TAG: String = "causal-bs-locorg-v1"
    const val ASSET_FILE_NAME: String = "unified-200kT-p3-custom-fp16.tflite"
    const val PRIMARY_URL: String =
        "https://github.com/WluhWluh/bss-tflite/releases/download/$RELEASE_TAG/$ASSET_FILE_NAME"
    const val EXPECTED_BYTE_SIZE: Long = 2_649_928L
    const val EXPECTED_SHA256: String =
        "5e425ce25227182c5a51db4931dcaa87881146c2cb0bce77879b3881818f1a45"
}

/**
 * Immutable UI state consumed by `KaraokeSettingsScreen` and player action menus.
 */
data class KaraokeUiState(
    val enabled: Boolean = false,
    val isPlaying: Boolean = false,
    val sessionPhase: KaraokeSessionPhase = KaraokeSessionPhase.IDLE,
    val unsupportedReason: KaraokeUnsupportedReason? = null,
    val performanceLoadPercent: Int? = null,
    val savedBlend: Float = KaraokeMixCurve.DEFAULT_BLEND,
    val liveBlend: Float = KaraokeMixCurve.DEFAULT_BLEND,
    val localModelState: KaraokeLocalModelState = KaraokeLocalModelState.Missing,
    val transferState: KaraokeModelTransferState = KaraokeModelTransferState.Idle,
    val isHydrating: Boolean = false
) {
    val isModelReady: Boolean
        get() = localModelState is KaraokeLocalModelState.Present

    val isReadyToEnable: Boolean
        get() = isModelReady

    val hasCustomModelHashMismatch: Boolean
        get() = (localModelState as? KaraokeLocalModelState.Present)?.matchesPinnedHash == false

    val isTransferringModel: Boolean
        get() = transferState is KaraokeModelTransferState.Transferring

    val isUnsupportedTrack: Boolean
        get() = enabled && sessionPhase == KaraokeSessionPhase.BYPASS_UNSUPPORTED
}

/**
 * Host-side Karaoke controller contract decoupled from `media3-causal-separation`.
 */
interface KaraokeController {
    val state: StateFlow<KaraokeUiState>

    fun setEnabled(enabled: Boolean)
    fun previewBlend(blend: Float)
    fun commitBlend(blend: Float)
    fun resetBlend()
    fun forceDisableNow()
    fun refreshModelState()
    fun downloadOfficialModel()
    fun downloadModelFromUrl(url: String)
    fun importLocalModel(uriString: String)
    fun cancelModelTransfer()
    fun deleteModel()
}

/**
 * No-op placeholder controller for Compose previews and unit tests without a playback runtime.
 *
 * Keeps the model state truthfully reported as missing (`Not installed`) so the UI never pretends
 * real-time separation is running without a backend runtime.
 */
class StubKaraokeController : KaraokeController {
    private val _state = MutableStateFlow(KaraokeUiState())
    override val state: StateFlow<KaraokeUiState> = _state.asStateFlow()

    override fun setEnabled(enabled: Boolean) {
        if (enabled && !_state.value.isReadyToEnable) return
        _state.update { it.copy(enabled = enabled) }
    }

    override fun previewBlend(blend: Float) {
        val sanitized = KaraokeMixCurve.sanitizeBlend(blend)
        _state.update { it.copy(liveBlend = sanitized) }
    }

    override fun commitBlend(blend: Float) {
        val sanitized = KaraokeMixCurve.sanitizeBlend(blend)
        _state.update { it.copy(liveBlend = sanitized, savedBlend = sanitized) }
    }

    override fun resetBlend() {
        commitBlend(KaraokeMixCurve.DEFAULT_BLEND)
    }

    override fun forceDisableNow() {
        _state.update {
            it.copy(
                enabled = false,
                sessionPhase = KaraokeSessionPhase.IDLE,
                unsupportedReason = null,
                performanceLoadPercent = null
            )
        }
    }

    override fun refreshModelState() = Unit
    override fun downloadOfficialModel() = Unit
    override fun downloadModelFromUrl(url: String) = Unit
    override fun importLocalModel(uriString: String) = Unit
    override fun cancelModelTransfer() = Unit
    override fun deleteModel() = Unit
}
