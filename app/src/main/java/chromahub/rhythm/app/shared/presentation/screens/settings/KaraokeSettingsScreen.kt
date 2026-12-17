/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package chromahub.rhythm.app.shared.presentation.screens.settings

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.audio.KaraokeBannerEvent
import chromahub.rhythm.app.core.domain.audio.KaraokeController
import chromahub.rhythm.app.core.domain.audio.KaraokeExclusivityPolicy
import chromahub.rhythm.app.core.domain.audio.KaraokeLocalModelState
import chromahub.rhythm.app.core.domain.audio.KaraokeMixCurve
import chromahub.rhythm.app.core.domain.audio.KaraokeModelSpec
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferFailureReason
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferSource
import chromahub.rhythm.app.core.domain.audio.KaraokeModelTransferState
import chromahub.rhythm.app.core.domain.audio.KaraokeSessionPhase
import chromahub.rhythm.app.core.domain.audio.KaraokeUiState
import chromahub.rhythm.app.core.domain.audio.KaraokeUnsupportedReason
import chromahub.rhythm.app.infrastructure.audio.karaoke.KaraokeControllerRegistry
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.rememberSyncedSliderState
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import chromahub.rhythm.app.ui.theme.ActiveItemShape
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Real-time Karaoke (vocal/accompaniment mix) settings screen combining the master enable toggle,
 * center-anchored bidirectional mix slider with live status, and collapsible inline Model
 * download/import management.
 */
@Composable
fun KaraokeSettingsScreen(
    onBackClick: () -> Unit,
    controller: KaraokeController? = null
) {
    val context = LocalContext.current
    val appSettings = remember(context) { AppSettings.getInstance(context) }
    val activeController = remember(context, controller) {
        controller ?: KaraokeControllerRegistry.get(context)
    }
    val uiState by activeController.state.collectAsState()
    val rawRoutingMode by appSettings.audioRoutingMode.collectAsState()
    val rawAudioOffloadEnabled by appSettings.audioOffloadEnabled.collectAsState()
    val isOffloadEnforcedByLiteMode by appSettings.isOffloadEnforcedByLiteMode.collectAsState()
    val isKaraokeHoldingAudio by appSettings.isKaraokeSessionHoldingAudio.collectAsState()
    val hapticFeedback = LocalHapticFeedback.current

    val effectivePausedBanner = KaraokeExclusivityPolicy.resolvePausedBanner(
        rawAudioRoutingMode = rawRoutingMode,
        rawAudioOffloadEnabled = rawAudioOffloadEnabled,
        isOffloadEnforcedByLiteMode = isOffloadEnforcedByLiteMode
    )

    var modelExpanded by rememberSaveable { mutableStateOf(false) }
    var appliedInitialAutoExpand by rememberSaveable { mutableStateOf(false) }
    var modelHighlightToken by remember { mutableIntStateOf(0) }

    LifecycleResumeEffect(activeController) {
        activeController.refreshModelState()
        onPauseOrDispose {}
    }

    // Wait for initial state hydration before auto-expanding so the Model section does not flash
    // open while an already-installed model is still being checked.
    LaunchedEffect(uiState.isHydrating) {
        if (!uiState.isHydrating && !appliedInitialAutoExpand) {
            appliedInitialAutoExpand = true
            if (!uiState.isModelReady) {
                modelExpanded = true
                delay(InitialHighlightDelayMs)
                modelHighlightToken++
            }
        }
    }

    // Android SAF does not consistently report a MIME type for .tflite model files.
    val importModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            activeController.importLocalModel(uri.toString())
        }
    }

    val headerSubtitle = when {
        uiState.isHydrating -> stringResource(R.string.karaoke_summary_checking)
        !uiState.enabled && !uiState.isModelReady -> stringResource(R.string.karaoke_setup_required)
        !uiState.enabled && isKaraokeHoldingAudio && effectivePausedBanner != null ->
            stringResource(R.string.karaoke_grace_standby_restore_hint)
        !uiState.enabled -> when (effectivePausedBanner) {
            KaraokeBannerEvent.PausedBitPerfect ->
                stringResource(R.string.karaoke_pauses_bit_perfect_hint)
            KaraokeBannerEvent.PausedLiteModeOffload ->
                stringResource(R.string.karaoke_pauses_lite_mode_offload_hint)
            KaraokeBannerEvent.PausedAudioOffload ->
                stringResource(R.string.karaoke_pauses_audio_offload_hint)
            else -> null
        }
        else -> null
    }

    val onToggleRequested: (Boolean) -> Unit = { wantEnabled ->
        if (wantEnabled && !uiState.isReadyToEnable) {
            hapticFeedback.performHapticFeedback(HapticFeedbackType.ToggleOff)
            modelExpanded = true
            modelHighlightToken++
        } else {
            hapticFeedback.performHapticFeedback(
                if (wantEnabled) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff
            )
            activeController.setEnabled(wantEnabled)
        }
    }

    CollapsibleHeaderScreen(
        title = stringResource(R.string.settings_karaoke_title),
        showBackButton = true,
        onBackClick = onBackClick,
        headerContent = {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (uiState.enabled) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainer
                    }
                ),
                shape = ActiveItemShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            enabled = !uiState.isHydrating,
                            value = uiState.enabled,
                            role = Role.Switch,
                            onValueChange = onToggleRequested
                        )
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = MaterialSymbolIcon("mic_external_on", filled = true),
                        contentDescription = null,
                        tint = if (uiState.enabled) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.size(35.dp)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(
                                if (uiState.enabled) R.string.status_active else R.string.status_disabled
                            ),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        if (headerSubtitle != null) {
                            Text(
                                text = headerSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    TunerAnimatedSwitch(
                        checked = uiState.enabled,
                        onCheckedChange = onToggleRequested,
                        enabled = !uiState.isHydrating
                    )
                }
            }
        }
    ) { modifier ->
        LazyColumn(
            contentPadding = PaddingValues(
                top = 16.dp,
                bottom = 24.dp + LocalMiniPlayerPadding.current.calculateBottomPadding()
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(horizontal = 24.dp)
        ) {
            item(key = "karaoke_mix_controls") {
                AnimatedVisibility(
                    visible = uiState.enabled,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    KaraokeMixCard(
                        uiState = uiState,
                        onPreviewBlend = activeController::previewBlend,
                        onCommitBlend = activeController::commitBlend,
                        onResetBlend = {
                            hapticFeedback.performHapticFeedback(HapticFeedbackType.Confirm)
                            activeController.resetBlend()
                        }
                    )
                }
            }

            item(key = "karaoke_model_section") {
                KaraokeCollapsibleSection(
                    title = stringResource(R.string.karaoke_section_model),
                    summary = modelSummaryText(uiState),
                    expanded = modelExpanded,
                    highlightToken = modelHighlightToken,
                    onToggleExpanded = { modelExpanded = !modelExpanded }
                ) {
                    KaraokeModelSectionContent(
                        uiState = uiState,
                        onDownloadOfficial = activeController::downloadOfficialModel,
                        onDownloadFromUrl = activeController::downloadModelFromUrl,
                        onImportFile = { importModelLauncher.launch(arrayOf("*/*")) },
                        onCancelTransfer = activeController::cancelModelTransfer,
                        onDeleteModel = activeController::deleteModel
                    )
                }
            }
        }
    }
}

@Composable
private fun KaraokeMixCard(
    uiState: KaraokeUiState,
    onPreviewBlend: (Float) -> Unit,
    onCommitBlend: (Float) -> Unit,
    onResetBlend: () -> Unit
) {
    val hapticFeedback = LocalHapticFeedback.current
    var sliderBlend by remember {
        mutableFloatStateOf(KaraokeMixCurve.sanitizeBlend(uiState.liveBlend))
    }
    LaunchedEffect(uiState.liveBlend) {
        sliderBlend = KaraokeMixCurve.sanitizeBlend(uiState.liveBlend)
    }
    val blendSliderState = rememberSyncedSliderState(
        value = sliderBlend,
        valueRange = 0f..1f
    )
    val sliderCd = stringResource(R.string.karaoke_mix_slider_cd)
    val mixStateDescription = mixAccessibilityStateDescription(sliderBlend)
    val statusLine = expandedStatusLineText(uiState)

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardCornerRadius))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(16.dp)
    ) {
        // Keep Vocals on the left and Accompaniment on the right to match the 0f..1f slider in RTL locales.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (uiState.isUnsupportedTrack) UnsupportedSliderAlpha else 1f)
            ) {
                Slider(
                    state = blendSliderState,
                    onValueChange = { value ->
                        sliderBlend = value
                        onPreviewBlend(value)
                    },
                    onValueChangeFinished = {
                        hapticFeedback.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        onCommitBlend(sliderBlend)
                    },
                    track = { state ->
                        SliderDefaults.CenteredTrack(
                            sliderState = state,
                            trackCornerSize = MixTrackCornerSize,
                            modifier = Modifier.height(MixTrackHeight)
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = sliderCd
                            stateDescription = mixStateDescription
                        }
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                ) {
                    Text(
                        text = stringResource(R.string.karaoke_mix_vocals),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Start,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )

                    IconButton(
                        onClick = {
                            sliderBlend = KaraokeMixCurve.DEFAULT_BLEND
                            onResetBlend()
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = MaterialSymbolIcon("restart_alt"),
                            contentDescription = stringResource(R.string.karaoke_mix_reset_cd),
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Text(
                        text = stringResource(R.string.karaoke_mix_accompaniment),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.End,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        if (statusLine != null) {
            Text(
                text = statusLine,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
    }
}

@Composable
private fun KaraokeCollapsibleSection(
    title: String,
    summary: String,
    expanded: Boolean,
    highlightToken: Int,
    onToggleExpanded: () -> Unit,
    content: @Composable () -> Unit
) {
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "karaokeCollapsibleArrow"
    )
    val stateLabel = stringResource(
        if (expanded) R.string.karaoke_section_expanded else R.string.karaoke_section_collapsed
    )
    val highlightProgress = remember { Animatable(0f) }
    LaunchedEffect(highlightToken) {
        if (highlightToken > 0) {
            highlightProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = HighlightFadeInDurationMs,
                    easing = FastOutSlowInEasing
                )
            )
            delay(HighlightHoldDurationMs)
            highlightProgress.animateTo(
                targetValue = 0f,
                animationSpec = tween(
                    durationMillis = HighlightFadeOutDurationMs,
                    easing = FastOutSlowInEasing
                )
            )
        }
    }
    val baseContainerColor = MaterialTheme.colorScheme.surfaceContainer
    val highlightOverlayColor = MaterialTheme.colorScheme.onSurface

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardCornerRadius))
            .drawBehind {
                drawRect(baseContainerColor)
                val alpha = highlightProgress.value * HighlightOverlayMaxAlpha
                if (alpha > 0f) {
                    drawRect(highlightOverlayColor.copy(alpha = alpha))
                }
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpanded)
                .semantics { stateDescription = stateLabel }
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = summary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            Icon(
                imageVector = MaterialSymbolIcon("keyboard_arrow_down"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(arrowRotation)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, bottom = 16.dp)
            ) {
                content()
            }
        }
    }
}

private enum class KaraokeModelSourceMode {
    OFFICIAL_URL,
    CUSTOM_URL,
    LOCAL_FILE
}

@Composable
private fun KaraokeModelSectionContent(
    uiState: KaraokeUiState,
    onDownloadOfficial: () -> Unit,
    onDownloadFromUrl: (String) -> Unit,
    onImportFile: () -> Unit,
    onCancelTransfer: () -> Unit,
    onDeleteModel: () -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var sourceMode by remember { mutableStateOf(KaraokeModelSourceMode.OFFICIAL_URL) }
    // Remember the last URL mode so the field keeps its text during AnimatedVisibility exit to LOCAL_FILE.
    var lastUrlMode by remember { mutableStateOf(KaraokeModelSourceMode.OFFICIAL_URL) }
    var customUrlInput by remember { mutableStateOf("") }
    var sourceMenuExpanded by remember { mutableStateOf(false) }

    when (val model = uiState.localModelState) {
        is KaraokeLocalModelState.Present -> {
            Text(
                text = stringResource(
                    R.string.karaoke_model_installed_detail,
                    Formatter.formatShortFileSize(context, model.byteSize),
                    model.sha256.take(12)
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            if (uiState.hasCustomModelHashMismatch) {
                Text(
                    text = stringResource(R.string.karaoke_model_custom_hash_notice),
                    color = MaterialTheme.colorScheme.tertiary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (!uiState.isTransferringModel) {
                OutlinedButton(
                    onClick = onDeleteModel,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = MaterialSymbolIcon("delete"),
                        contentDescription = null,
                        modifier = Modifier.size(ButtonDefaults.IconSize)
                    )
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(text = stringResource(R.string.karaoke_model_action_delete_current))
                }
            }
        }

        KaraokeLocalModelState.Missing -> {
            Text(
                text = stringResource(R.string.karaoke_model_missing_detail),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    when (val transfer = uiState.transferState) {
        is KaraokeModelTransferState.Transferring -> {
            val labelRes = when (transfer.source) {
                KaraokeModelTransferSource.OFFICIAL -> if (transfer.usingMirror) {
                    R.string.karaoke_model_transfer_official_mirror
                } else {
                    R.string.karaoke_model_transfer_official
                }
                KaraokeModelTransferSource.CUSTOM_URL -> R.string.karaoke_model_transfer_custom_url
                KaraokeModelTransferSource.LOCAL_URI -> R.string.karaoke_model_transfer_local_uri
            }
            Text(
                text = stringResource(labelRes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            val total = transfer.totalBytes
            if (total != null && total > 0L) {
                val fraction = (transfer.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            OutlinedButton(
                onClick = onCancelTransfer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = MaterialSymbolIcon("close"),
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize)
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(text = stringResource(R.string.karaoke_model_action_cancel))
            }
        }

        is KaraokeModelTransferState.LastTransferFailed -> {
            Text(
                text = transferFailureMessage(transfer),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }

        KaraokeModelTransferState.Idle -> Unit
    }

    if (!uiState.isTransferringModel) {
        val trimmedCustomUrl = customUrlInput.trim()
        val isCustomUrlValid = trimmedCustomUrl.startsWith("https://", ignoreCase = true) &&
            trimmedCustomUrl.length > "https://".length

        Column(modifier = Modifier.fillMaxWidth()) {
            AnimatedVisibility(
                visible = sourceMode != KaraokeModelSourceMode.LOCAL_FILE,
                enter = fadeIn(
                    animationSpec = tween(
                        durationMillis = UrlFieldFadeInDurationMs,
                        easing = FastOutSlowInEasing
                    )
                ) + expandVertically(
                    animationSpec = tween(
                        durationMillis = UrlFieldExpandDurationMs,
                        easing = FastOutSlowInEasing
                    ),
                    expandFrom = Alignment.Top
                ),
                exit = fadeOut(
                    animationSpec = tween(
                        durationMillis = UrlFieldFadeOutDurationMs,
                        easing = FastOutSlowInEasing
                    )
                ) + shrinkVertically(
                    animationSpec = tween(
                        durationMillis = UrlFieldExpandDurationMs,
                        easing = FastOutSlowInEasing
                    ),
                    shrinkTowards = Alignment.Top
                )
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    val isOfficialUrl = lastUrlMode == KaraokeModelSourceMode.OFFICIAL_URL
                    OutlinedTextField(
                        value = if (isOfficialUrl) {
                            KaraokeModelSpec.PRIMARY_URL
                        } else {
                            customUrlInput
                        },
                        onValueChange = { input ->
                            if (!isOfficialUrl) {
                                // Strip line breaks from pasted URLs while keeping a fixed wrapped 3-line display box.
                                customUrlInput = input.replace("\n", "").replace("\r", "")
                            }
                        },
                        readOnly = isOfficialUrl,
                        singleLine = false,
                        minLines = UrlFieldFixedLines,
                        maxLines = UrlFieldFixedLines,
                        textStyle = MaterialTheme.typography.bodySmall,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.karaoke_model_url_hint),
                                style = MaterialTheme.typography.bodySmall,
                                minLines = UrlFieldFixedLines,
                                maxLines = UrlFieldFixedLines
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                }
            }

            val leadingLabelRes = if (uiState.isModelReady) {
                when (sourceMode) {
                    KaraokeModelSourceMode.OFFICIAL_URL -> R.string.karaoke_model_action_replace_official
                    KaraokeModelSourceMode.CUSTOM_URL -> R.string.karaoke_model_action_replace_custom
                    KaraokeModelSourceMode.LOCAL_FILE -> R.string.karaoke_model_action_replace_local
                }
            } else {
                when (sourceMode) {
                    KaraokeModelSourceMode.OFFICIAL_URL -> R.string.karaoke_model_action_download_official
                    KaraokeModelSourceMode.CUSTOM_URL -> R.string.karaoke_model_action_download_custom
                    KaraokeModelSourceMode.LOCAL_FILE -> R.string.karaoke_model_action_import_local
                }
            }
            val leadingEnabled = sourceMode != KaraokeModelSourceMode.CUSTOM_URL || isCustomUrlValid

            SplitButtonLayout(
                modifier = Modifier.fillMaxWidth(),
                leadingButton = {
                    SplitButtonDefaults.TonalLeadingButton(
                        onClick = {
                            when (sourceMode) {
                                KaraokeModelSourceMode.OFFICIAL_URL -> onDownloadOfficial()
                                KaraokeModelSourceMode.CUSTOM_URL -> onDownloadFromUrl(trimmedCustomUrl)
                                KaraokeModelSourceMode.LOCAL_FILE -> onImportFile()
                            }
                        },
                        enabled = leadingEnabled,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = MaterialSymbolIcon(
                                if (sourceMode == KaraokeModelSourceMode.LOCAL_FILE) "folder" else "download"
                            ),
                            contentDescription = null,
                            modifier = Modifier.size(SplitButtonDefaults.LeadingIconSize)
                        )
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(
                            text = stringResource(leadingLabelRes),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                trailingButton = {
                    Box {
                        SplitButtonDefaults.TonalTrailingButton(
                            checked = sourceMenuExpanded,
                            onCheckedChange = { sourceMenuExpanded = it }
                        ) {
                            val menuArrowRotation by animateFloatAsState(
                                targetValue = if (sourceMenuExpanded) 180f else 0f,
                                label = "karaokeModelSourceMenuArrow"
                            )
                            Icon(
                                imageVector = MaterialSymbolIcon("keyboard_arrow_down"),
                                contentDescription = stringResource(R.string.karaoke_model_source_menu_cd),
                                modifier = Modifier
                                    .size(SplitButtonDefaults.TrailingIconSize)
                                    .graphicsLayer { rotationZ = menuArrowRotation }
                            )
                        }

                        DropdownMenu(
                            expanded = sourceMenuExpanded,
                            onDismissRequest = { sourceMenuExpanded = false }
                        ) {
                            KaraokeModelSourceMode.entries.forEach { mode ->
                                val selected = mode == sourceMode
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(
                                                when (mode) {
                                                    KaraokeModelSourceMode.OFFICIAL_URL ->
                                                        R.string.karaoke_model_source_official_url
                                                    KaraokeModelSourceMode.CUSTOM_URL ->
                                                        R.string.karaoke_model_source_custom_url
                                                    KaraokeModelSourceMode.LOCAL_FILE ->
                                                        R.string.karaoke_model_source_local_file
                                                }
                                            )
                                        )
                                    },
                                    trailingIcon = if (selected) {
                                        {
                                            Icon(
                                                imageVector = MaterialSymbolIcon("check"),
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        if (mode != sourceMode) {
                                            focusManager.clearFocus()
                                            if (mode != KaraokeModelSourceMode.LOCAL_FILE) {
                                                customUrlInput = ""
                                                lastUrlMode = mode
                                            }
                                            sourceMode = mode
                                        }
                                        sourceMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun transferFailureMessage(failure: KaraokeModelTransferState.LastTransferFailed): String =
    when (failure.reason) {
        KaraokeModelTransferFailureReason.INVALID_URL ->
            stringResource(R.string.karaoke_model_error_invalid_url)
        KaraokeModelTransferFailureReason.HTTPS_REQUIRED ->
            stringResource(R.string.karaoke_model_error_https_required)
        KaraokeModelTransferFailureReason.HTTP_ERROR -> {
            val code = failure.httpStatusCode
            if (code != null) {
                stringResource(R.string.karaoke_model_error_http_code, code)
            } else {
                stringResource(R.string.karaoke_model_error_download_failed)
            }
        }
        KaraokeModelTransferFailureReason.FILE_TOO_LARGE ->
            stringResource(R.string.karaoke_model_error_file_too_large)
        KaraokeModelTransferFailureReason.EMPTY_FILE ->
            stringResource(R.string.karaoke_model_error_empty_file)
        KaraokeModelTransferFailureReason.HTML_ERROR_PAGE ->
            stringResource(R.string.karaoke_model_error_html_page)
        KaraokeModelTransferFailureReason.INCOMPLETE_DOWNLOAD ->
            stringResource(R.string.karaoke_model_error_incomplete)
        KaraokeModelTransferFailureReason.CHECKSUM_MISMATCH ->
            stringResource(R.string.karaoke_model_error_checksum)
        KaraokeModelTransferFailureReason.UNABLE_TO_OPEN_FILE ->
            stringResource(R.string.karaoke_model_error_open_file)
        KaraokeModelTransferFailureReason.OFFICIAL_SPEC_UNCONFIGURED,
        KaraokeModelTransferFailureReason.TRANSFER_FAILED ->
            if (failure.source == KaraokeModelTransferSource.LOCAL_URI) {
                stringResource(R.string.karaoke_model_error_import_failed)
            } else {
                stringResource(R.string.karaoke_model_error_download_failed)
            }
    }

@Composable
private fun expandedStatusLineText(uiState: KaraokeUiState): String? =
    when (uiState.sessionPhase) {
        KaraokeSessionPhase.RUNNING_WET -> {
            if (!uiState.isPlaying) {
                stringResource(R.string.karaoke_status_performance_load_idle)
            } else {
                val load = uiState.performanceLoadPercent
                if (load != null) {
                    stringResource(R.string.karaoke_status_performance_load, load)
                } else {
                    stringResource(R.string.karaoke_status_starting)
                }
            }
        }
        KaraokeSessionPhase.LOADING_MODEL ->
            stringResource(R.string.karaoke_status_loading_model)
        KaraokeSessionPhase.PREFILLING ->
            stringResource(R.string.karaoke_status_starting)
        KaraokeSessionPhase.BYPASS_UNSUPPORTED -> when (uiState.unsupportedReason) {
            KaraokeUnsupportedReason.PASSTHROUGH_NO_PCM_FALLBACK ->
                stringResource(R.string.karaoke_status_unavailable_passthrough)
            KaraokeUnsupportedReason.OPUS_AMBISONICS ->
                stringResource(R.string.karaoke_status_unavailable_ambisonics)
            KaraokeUnsupportedReason.FORMAT_OR_CHANNEL_UNSUPPORTED,
            null -> stringResource(R.string.karaoke_status_unavailable_format)
        }
        KaraokeSessionPhase.IDLE ->
            if (uiState.enabled && !uiState.isPlaying) {
                stringResource(R.string.karaoke_status_performance_load_idle)
            } else {
                null
            }
        KaraokeSessionPhase.GRACE_UNITY,
        KaraokeSessionPhase.DEGRADED -> null
    }

@Composable
private fun modelSummaryText(uiState: KaraokeUiState): String {
    if (uiState.isHydrating) {
        return stringResource(R.string.karaoke_summary_checking)
    }
    return when (val transfer = uiState.transferState) {
        is KaraokeModelTransferState.Transferring -> {
            val total = transfer.totalBytes
            if (transfer.source == KaraokeModelTransferSource.LOCAL_URI) {
                stringResource(R.string.karaoke_summary_importing)
            } else if (total != null && total > 0L) {
                val pct = ((transfer.downloadedBytes * 100L) / total).toInt().coerceIn(0, 100)
                stringResource(R.string.karaoke_summary_downloading_percent, pct)
            } else {
                stringResource(R.string.karaoke_summary_downloading)
            }
        }
        KaraokeModelTransferState.Idle,
        is KaraokeModelTransferState.LastTransferFailed -> when {
            !uiState.isModelReady -> stringResource(R.string.karaoke_summary_not_installed)
            uiState.hasCustomModelHashMismatch -> stringResource(R.string.karaoke_summary_ready_custom)
            else -> stringResource(R.string.karaoke_summary_ready)
        }
    }
}

@Composable
private fun mixAccessibilityStateDescription(blend: Float): String {
    val gains = KaraokeMixCurve.gainsForBlend(blend)
    val vocalPct = (gains.vocalGain * 100f).roundToInt()
    val accompPct = (gains.accompGain * 100f).roundToInt()
    return when {
        vocalPct == 100 && accompPct == 100 -> stringResource(R.string.karaoke_mix_state_balanced)
        accompPct == 0 -> stringResource(R.string.karaoke_mix_state_vocals_only)
        vocalPct == 0 -> stringResource(R.string.karaoke_mix_state_accompaniment_only)
        else -> stringResource(R.string.karaoke_mix_state_ratio, vocalPct, accompPct)
    }
}

private val CardCornerRadius = 20.dp
private val MixTrackCornerSize = 12.dp
private val MixTrackHeight = 40.dp
private const val UnsupportedSliderAlpha = 0.45f
private const val HighlightOverlayMaxAlpha = 0.12f
private const val InitialHighlightDelayMs = 180L
private const val HighlightFadeInDurationMs = 150
private const val HighlightHoldDurationMs = 120L
private const val HighlightFadeOutDurationMs = 360
private const val UrlFieldFixedLines = 3
private const val UrlFieldFadeInDurationMs = 180
private const val UrlFieldFadeOutDurationMs = 140
private const val UrlFieldExpandDurationMs = 220
