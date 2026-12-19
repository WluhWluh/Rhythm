/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.audio

import android.net.Uri
import chromahub.rhythm.app.core.domain.audio.KaraokeBannerEvent
import chromahub.rhythm.app.core.domain.audio.KaraokeLocalModelState
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferFailureReason
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferSource
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferState
import chromahub.rhythm.app.core.domain.audio.KaraokeSessionPhase
import chromahub.rhythm.app.core.domain.audio.KaraokeUnsupportedReason
import chromahub.rhythm.app.infrastructure.audio.karaoke.KaraokeExclusivitySyncGuard
import chromahub.rhythm.app.infrastructure.audio.karaoke.RhythmKaraokeController
import chromahub.rhythm.app.infrastructure.audio.karaoke.toKaraokeBannerEvent
import chromahub.rhythm.app.infrastructure.audio.karaoke.toKaraokeUiState
import io.github.wluhwluh.separation.core.model.HashMatchStatus
import io.github.wluhwluh.separation.core.model.LocalModelState
import io.github.wluhwluh.separation.core.model.ModelTransferFailureReason
import io.github.wluhwluh.separation.core.model.ModelTransferSource
import io.github.wluhwluh.separation.core.model.ModelTransferState
import io.github.wluhwluh.separation.core.model.SessionCreationFailureReason
import io.github.wluhwluh.separation.media3.model.SeparationExternalBlockReason
import io.github.wluhwluh.separation.media3.model.SeparationPlaybackEvent
import io.github.wluhwluh.separation.media3.model.SeparationSessionPhase
import io.github.wluhwluh.separation.media3.model.SeparationUnsupportedReason
import io.github.wluhwluh.separation.media3.model.SourceSeparationState
import io.github.wluhwluh.separation.media3.model.UnsupportedNoticeTrigger
import io.github.wluhwluh.separation.media3.playback.PlaybackSeparationSnapshot
import io.github.wluhwluh.separation.media3.playback.SourceSeparationController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RhythmKaraokeRuntimeTest {

    @Test
    fun syncGuard_preservesGraceHoldingAfterManualDisable() {
        val guard = KaraokeExclusivitySyncGuard()

        assertEquals(true to false, guard.resolve(userEnabled = true, isAudioOffloadBlocked = false))
        assertEquals(true to true, guard.resolve(userEnabled = true, isAudioOffloadBlocked = true))
        // Manual disable keeps holding audio during the 15 s grace window.
        assertEquals(false to true, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
        // Grace expiry drops occupancy cleanly.
        assertEquals(false to false, guard.resolve(userEnabled = false, isAudioOffloadBlocked = false))
    }

    @Test
    fun syncGuard_suppressesStaleHoldingDuringAndAfterForceDisableUntilReleased() {
        val guard = KaraokeExclusivitySyncGuard()

        guard.onBeginForceDisable()
        // Any snapshot while forceDisableNow() is executing is ignored.
        assertNull(guard.resolve(userEnabled = true, isAudioOffloadBlocked = true))
        assertNull(guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
        guard.onEndForceDisable()

        // Audio thread has not drained ControlCommand.ForceDisable yet.
        assertEquals(false to false, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
        // Once the sink finishes disabling, suppression clears for subsequent grace windows.
        assertEquals(false to false, guard.resolve(userEnabled = false, isAudioOffloadBlocked = false))
        assertEquals(false to true, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
    }

    @Test
    fun syncGuard_allowsReEnableBeforeForceDisableDrainsAndHandlesConcurrentLoser() {
        val guard = KaraokeExclusivitySyncGuard()

        // Concurrent enable request while forceDisableNow is still running must not drop suppression
        // if forceDisableNow ultimately wins ordering in the coordinator.
        guard.onBeginForceDisable()
        guard.onEnableRequested()
        guard.onEndForceDisable()
        assertEquals(false to false, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))

        // If enable later wins (even while sink still reports offload blocked), suppression clears.
        assertEquals(true to true, guard.resolve(userEnabled = true, isAudioOffloadBlocked = true))
        assertEquals(false to true, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
    }

    @Test
    fun syncGuard_handlesNestedForceDisableCalls() {
        val guard = KaraokeExclusivitySyncGuard()

        guard.onBeginForceDisable()
        guard.onBeginForceDisable()
        guard.onEndForceDisable()
        assertNull(guard.resolve(userEnabled = false, isAudioOffloadBlocked = false))

        guard.onEndForceDisable()
        assertEquals(false to false, guard.resolve(userEnabled = false, isAudioOffloadBlocked = true))
    }

    @Test
    fun controller_syncsExclusivitySynchronouslyOnEnableAndForceDisable() {
        val snapshot = MutableStateFlow(PlaybackSeparationSnapshot())
        val events = MutableSharedFlow<SeparationPlaybackEvent>(extraBufferCapacity = 8)
        val fakeDelegate = FakeSourceSeparationController(
            onSetEnabled = { enabled ->
                snapshot.value = snapshot.value.copy(
                    userEnabled = enabled,
                    isAudioOffloadBlocked = true
                )
            },
            onForceDisable = {
                // Simulate playing sink where userEnabled flips false immediately while the audio
                // thread still briefly reports isAudioOffloadBlocked = true.
                snapshot.value = snapshot.value.copy(
                    userEnabled = false,
                    isAudioOffloadBlocked = true
                )
            }
        )
        val observed = mutableListOf<Pair<Boolean, Boolean>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = RhythmKaraokeController(
                delegate = fakeDelegate,
                snapshotFlow = snapshot,
                playbackEvents = events,
                onExclusivityChanged = { enabled, holding -> observed += enabled to holding },
                onBannerEvent = {},
                scope = scope
            )
            observed.clear()

            controller.setEnabled(true)
            assertTrue(observed.contains(true to true))

            observed.clear()
            controller.forceDisableNow()
            assertEquals(listOf(false to false), observed)

            // Re-emitting a stale (false, true) snapshot must still stay (false, false).
            observed.clear()
            snapshot.value = PlaybackSeparationSnapshot(userEnabled = false, isAudioOffloadBlocked = true, performanceLoadPercent = 12)
            assertEquals(listOf(false to false), observed)

            // Deleting the model applies the same force-disable guard.
            controller.setEnabled(true)
            observed.clear()
            controller.deleteModel()
            assertEquals(listOf(false to false), observed)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toKaraokeUiState_mapsModelHashStatusAndTransferStates() {
        val present = toKaraokeUiState(
            SourceSeparationState(
                enabled = true,
                isPlaying = true,
                sessionPhase = SeparationSessionPhase.RUNNING_WET,
                performanceLoadPercent = 18,
                savedBlend = 0.25f,
                liveBlend = 0.75f,
                localModelState = LocalModelState.Present(
                    file = File("model.tflite"),
                    byteSize = 2_649_928L,
                    sha256 = "abcd",
                    hashMatchStatus = HashMatchStatus.MISMATCH_WITH_PINNED
                ),
                transferState = ModelTransferState.Transferring(
                    source = ModelTransferSource.OFFICIAL,
                    usingMirror = true,
                    downloadedBytes = 100L,
                    totalBytes = 200L
                ),
                isHydrating = false
            )
        )
        assertTrue(present.enabled)
        assertTrue(present.isPlaying)
        assertEquals(KaraokeSessionPhase.RUNNING_WET, present.sessionPhase)
        assertEquals(18, present.performanceLoadPercent)
        assertEquals(0.25f, present.savedBlend, 0f)
        assertEquals(0.75f, present.liveBlend, 0f)
        assertFalse(present.isHydrating)
        val model = present.localModelState as KaraokeLocalModelState.Present
        assertFalse(model.matchesPinnedHash)
        assertTrue(present.hasCustomModelHashMismatch)
        assertEquals(
            KaraokeModelTransferState.Transferring(
                source = KaraokeModelTransferSource.OFFICIAL,
                downloadedBytes = 100L,
                totalBytes = 200L,
                usingMirror = true
            ),
            present.transferState
        )

        val failed = toKaraokeUiState(
            SourceSeparationState(
                sessionPhase = SeparationSessionPhase.BYPASS_UNSUPPORTED,
                unsupportedReason = SeparationUnsupportedReason.OPUS_AMBISONICS,
                localModelState = LocalModelState.Present(
                    file = File("model.tflite"),
                    byteSize = 1L,
                    sha256 = "ef01",
                    hashMatchStatus = HashMatchStatus.NO_PINNED_SPEC
                ),
                transferState = ModelTransferState.LastTransferFailed(
                    source = ModelTransferSource.CUSTOM_URL,
                    reason = ModelTransferFailureReason.HTTP_ERROR,
                    httpStatusCode = 404
                ),
                isHydrating = true
            )
        )
        assertEquals(KaraokeSessionPhase.BYPASS_UNSUPPORTED, failed.sessionPhase)
        assertEquals(KaraokeUnsupportedReason.OPUS_AMBISONICS, failed.unsupportedReason)
        assertFalse(failed.hasCustomModelHashMismatch)
        assertEquals(
            KaraokeModelTransferState.LastTransferFailed(
                source = KaraokeModelTransferSource.CUSTOM_URL,
                reason = KaraokeModelTransferFailureReason.HTTP_ERROR,
                httpStatusCode = 404
            ),
            failed.transferState
        )
    }

    @Test
    fun toKaraokeBannerEvent_mapsAllPlaybackEventsAndWarningFlags() {
        val cases = listOf(
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
                UnsupportedNoticeTrigger.ENABLED_ON_UNSUPPORTED_TRACK
            ) to (KaraokeBannerEvent.UnsupportedFormat to true),
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK,
                UnsupportedNoticeTrigger.TRACK_CHANGED_TO_UNSUPPORTED
            ) to (KaraokeBannerEvent.UnsupportedPassthrough to true),
            SeparationPlaybackEvent.UnsupportedTrackBypassed(
                SeparationUnsupportedReason.OPUS_AMBISONICS,
                UnsupportedNoticeTrigger.BLEND_COMMITTED_WHILE_UNSUPPORTED
            ) to (KaraokeBannerEvent.UnsupportedAmbisonics to true),
            SeparationPlaybackEvent.OverloadAutoDisabled(3, 120.0, 92.88) to
                (KaraokeBannerEvent.OverloadDisabled to true),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.MODEL_FILE_MISSING) to
                (KaraokeBannerEvent.ModelMissing to true),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.INVALID_TFLITE_FORMAT) to
                (KaraokeBannerEvent.ModelInvalid to true),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.MODEL_CONTRACT_MISMATCH) to
                (KaraokeBannerEvent.ModelInvalid to true),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.RUNTIME_UNAVAILABLE) to
                (KaraokeBannerEvent.RuntimeUnavailable to true),
            SeparationPlaybackEvent.SessionInitFailed(SessionCreationFailureReason.SESSION_INIT_FAILED) to
                (KaraokeBannerEvent.InitFailed to true),
            SeparationPlaybackEvent.RuntimeFaultDisabled("boom") to
                (KaraokeBannerEvent.RuntimeFault to true),
            SeparationPlaybackEvent.ExternalRouteBlocked(SeparationExternalBlockReason.BIT_PERFECT) to
                (KaraokeBannerEvent.PreemptedByBitPerfect to false),
            SeparationPlaybackEvent.ExternalRouteBlocked(SeparationExternalBlockReason.HOST_POLICY) to
                (KaraokeBannerEvent.PreemptedByLiteModeOffload to false)
        )
        for ((input, expected) in cases) {
            val mapped = toKaraokeBannerEvent(input)
            assertEquals("Mismatch for $input", expected.first, mapped)
            assertEquals("isWarning mismatch for $input", expected.second, mapped?.isWarning)
        }
        assertNull(
            toKaraokeBannerEvent(
                SeparationPlaybackEvent.ExternalRouteBlocked(SeparationExternalBlockReason.REMOTE_OUTPUT)
            )
        )
    }

    private class FakeSourceSeparationController(
        private val onSetEnabled: (Boolean) -> Unit = {},
        private val onForceDisable: () -> Unit = {}
    ) : SourceSeparationController {
        private val _state = MutableStateFlow(SourceSeparationState())
        override val state: StateFlow<SourceSeparationState> = _state.asStateFlow()

        override fun setEnabled(enabled: Boolean) = onSetEnabled(enabled)
        override fun previewBlend(blend: Float) = Unit
        override fun commitBlend(blend: Float) = Unit
        override fun resetBlend() = Unit
        override fun forceDisableNow() = onForceDisable()
        override fun refreshModelState() = Unit
        override fun downloadOfficialModel() = Unit
        override fun downloadModelFromUrl(url: String) = Unit
        override fun importLocalModel(uri: Uri) = Unit
        override fun cancelModelTransfer() = Unit
        override fun deleteModel() = onForceDisable()
    }
}
