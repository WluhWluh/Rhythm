/**
 * Rhythm
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.audio.KaraokeController
import chromahub.rhythm.app.core.domain.audio.KaraokeMixCurve
import chromahub.rhythm.app.core.domain.audio.KaraokeUiState
import chromahub.rhythm.app.infrastructure.audio.karaoke.KaraokeControllerRegistry
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs

private data class KaraokeQuickBlendSnapshot(
    val enabled: Boolean,
    val blend: Float
)

private fun KaraokeUiState.toQuickBlendSnapshot() = KaraokeQuickBlendSnapshot(
    enabled = enabled,
    blend = if (enabled) KaraokeMixCurve.sanitizeBlend(liveBlend) else KaraokeMixCurve.DEFAULT_BLEND
)

/**
 * Synchronous local intent for play-button quick blend clicks. Endpoint target decisions and
 * enable/disable deduplication must not read Compose snapshots that can lag behind rapid clicks;
 * optimistic state also drives the fill immediately while the controller confirms asynchronously.
 */
internal class QuickBlendIntentState(
    initialEnabled: Boolean,
    initialBlend: Float
) {
    var enabled by mutableStateOf(initialEnabled)
    var blend by mutableFloatStateOf(initialBlend)
    var enablePending by mutableStateOf(false)
    var disablePending by mutableStateOf(false)
    var blendPending by mutableStateOf(false)
    var startupFailureToken by mutableStateOf(0)
    // Snapshot captured for the current drag gesture only; not observed by composition.
    var dragStartEnabled: Boolean = false
    var dragStartBlend: Float = KaraokeMixCurve.DEFAULT_BLEND

    // Disabled Karaoke always presents a full (neutral) pill; do not leak a saved non-centered
    // blend from a previous session into the visual fill until Karaoke is actually enabled.
    fun displayedBlend(): Float =
        if (enabled) blend.coerceIn(0f, 1f) else KaraokeMixCurve.DEFAULT_BLEND
}

@Stable
internal class KaraokeQuickBlendUiState(
    private val intent: QuickBlendIntentState,
    private val controller: KaraokeController
) {
    val blend: Float
        get() = intent.displayedBlend()

    val startupFailureToken: Int
        get() = intent.startupFailureToken

    fun onEndpointClick(endpoint: Float) {
        val current = intent.displayedBlend()
        if (abs(current - endpoint) < 0.005f) {
            // Already at the selected pure end: preserve the recorded ratio and only close
            // Karaoke, letting the existing manual-disable grace path keep the sinks warm.
            if (intent.enabled) {
                intent.enabled = false
                intent.enablePending = false
                intent.blendPending = false
                intent.disablePending = true
                controller.setEnabled(false)
            }
        } else {
            val shouldEnable = !intent.enabled
            intent.blend = endpoint
            intent.enabled = true
            intent.blendPending = true
            if (shouldEnable) {
                intent.enablePending = true
                intent.disablePending = false
            }
            // Write the target before enabling so an auto-enabled session starts directly at the
            // requested pure endpoint; repeated clicks while already enabled only update gains.
            controller.commitBlend(endpoint)
            if (shouldEnable) {
                controller.setEnabled(true)
            }
        }
    }

    fun onBlendDragStart() {
        intent.dragStartEnabled = intent.enabled
        intent.dragStartBlend = intent.displayedBlend()
    }

    fun onBlendPreview(requested: Float) {
        val target = KaraokeMixCurve.sanitizeBlend(requested)
        val isCenter = abs(target - KaraokeMixCurve.DEFAULT_BLEND) < 0.005f
        if (!intent.enabled && isCenter) {
            // Still inside the neutral snap while Karaoke is off: no adjustment yet, so avoid
            // enabling a session at unity.
            return
        }
        val shouldEnable = !intent.enabled
        intent.blend = target
        intent.enabled = true
        intent.blendPending = true
        if (shouldEnable) {
            intent.enablePending = true
            intent.disablePending = false
            controller.setEnabled(true)
        }
        controller.previewBlend(target)
    }

    fun onBlendDragEnd(requested: Float) {
        val target = KaraokeMixCurve.sanitizeBlend(requested)
        val isCenter = abs(target - KaraokeMixCurve.DEFAULT_BLEND) < 0.005f
        if (isCenter) {
            if (intent.enabled) {
                intent.blend = KaraokeMixCurve.DEFAULT_BLEND
                intent.blendPending = false
                intent.enablePending = false
                intent.enabled = false
                intent.disablePending = true
                controller.commitBlend(KaraokeMixCurve.DEFAULT_BLEND)
                controller.setEnabled(false)
            } else {
                intent.blendPending = false
            }
        } else {
            val shouldEnable = !intent.enabled
            intent.blend = target
            intent.enabled = true
            intent.blendPending = true
            if (shouldEnable) {
                intent.enablePending = true
                intent.disablePending = false
            }
            controller.commitBlend(target)
            if (shouldEnable) {
                controller.setEnabled(true)
            }
        }
    }

    fun onBlendDragCancel() {
        if (intent.dragStartEnabled) {
            intent.enabled = true
            intent.blend = intent.dragStartBlend
            intent.blendPending = true
            controller.previewBlend(intent.dragStartBlend)
        } else if (intent.enabled) {
            // This drag auto-enabled Karaoke from off; cancel returns to the off presentation.
            intent.enabled = false
            intent.enablePending = false
            intent.blendPending = false
            intent.disablePending = true
            intent.blend = KaraokeMixCurve.DEFAULT_BLEND
            controller.setEnabled(false)
        }
    }
}

@Composable
internal fun rememberKaraokeQuickBlendUiState(): KaraokeQuickBlendUiState {
    val context = LocalContext.current
    val karaokeController = remember(context) { KaraokeControllerRegistry.get(context) }
    val karaokeQuickSyncFlow = remember(karaokeController) {
        karaokeController.state
            .map { it.toQuickBlendSnapshot() }
            .distinctUntilChanged()
    }
    val initialKaraokeSync = remember(karaokeController) {
        karaokeController.state.value.toQuickBlendSnapshot()
    }
    val karaokeSync by karaokeQuickSyncFlow.collectAsState(initial = initialKaraokeSync)
    val quickBlendIntent = remember(karaokeController) {
        QuickBlendIntentState(
            initialEnabled = initialKaraokeSync.enabled,
            initialBlend = initialKaraokeSync.blend
        )
    }
    val quickBlendUi = remember(karaokeController) {
        KaraokeQuickBlendUiState(quickBlendIntent, karaokeController)
    }
    val latestKaraokeSync by rememberUpdatedState(karaokeSync)
    LaunchedEffect(karaokeSync.enabled, karaokeSync.blend) {
        val state = quickBlendIntent
        val sync = karaokeSync
        if (state.enablePending && sync.enabled) {
            state.enablePending = false
        }
        if (state.disablePending && !sync.enabled) {
            state.disablePending = false
        }
        if (!state.enablePending && !state.disablePending) {
            val blendCaughtUp = !state.blendPending ||
                (sync.enabled == state.enabled &&
                    abs(sync.blend - state.blend) < 0.005f)
            if (blendCaughtUp) {
                state.blendPending = false
                state.enabled = sync.enabled
                state.blend = if (sync.enabled) sync.blend else KaraokeMixCurve.DEFAULT_BLEND
            }
        }
    }
    LaunchedEffect(
        quickBlendIntent.enablePending,
        quickBlendIntent.disablePending,
        quickBlendIntent.blendPending
    ) {
        val state = quickBlendIntent
        if (!state.enablePending && !state.disablePending && !state.blendPending) {
            return@LaunchedEffect
        }
        // If the controller never confirms (for example model unavailable or an external route
        // block), stop trusting the optimistic state after a short window.
        delay(800)
        if (state.enablePending || state.disablePending || state.blendPending) {
            val enableAttemptFailed = state.enablePending
            val sync = latestKaraokeSync
            state.enablePending = false
            state.disablePending = false
            state.blendPending = false
            state.enabled = sync.enabled
            state.blend = if (sync.enabled) sync.blend else KaraokeMixCurve.DEFAULT_BLEND
            val hostState = karaokeController.state.value
            if (enableAttemptFailed && !sync.enabled && !hostState.isReadyToEnable) {
                state.startupFailureToken++
            }
        }
    }
    return quickBlendUi
}

@Composable
internal fun KaraokeSliderStartupFailedDialog(
    onDismissRequest: () -> Unit,
    onSetUp: () -> Unit,
    onDisable: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        icon = {
            Icon(
                imageVector = MaterialSymbolIcon("mic_external_on", filled = true),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp)
            )
        },
        title = {
            Text(
                text = stringResource(R.string.settings_karaoke_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(top = 4.dp)
            ) {
                Text(text = stringResource(R.string.karaoke_slider_startup_failed_message))
                Text(text = stringResource(R.string.karaoke_model_missing_detail))
            }
        },
        confirmButton = {
            Button(
                onClick = onSetUp,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary
                )
            ) {
                Text(stringResource(R.string.karaoke_slider_action_set_up))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDisable) {
                Text(stringResource(R.string.karaoke_slider_action_disable))
            }
        },
        shape = RoundedCornerShape(24.dp)
    )
}
