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
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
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
import chromahub.rhythm.app.shared.presentation.components.getIconPalette
import chromahub.rhythm.app.shared.presentation.components.common.CollapsibleHeaderScreen
import chromahub.rhythm.app.shared.presentation.components.common.CookieHorizontalSlider
import chromahub.rhythm.app.shared.presentation.components.common.RhythmButtonSize
import chromahub.rhythm.app.shared.presentation.components.common.RhythmButtonType
import chromahub.rhythm.app.shared.presentation.components.common.RhythmDetailActionButton
import chromahub.rhythm.app.shared.presentation.components.common.RhythmDetailActionButtonFullWidth
import chromahub.rhythm.app.shared.presentation.components.common.RhythmGroupedButton
import chromahub.rhythm.app.shared.presentation.components.common.RhythmGroupedInputCard
import chromahub.rhythm.app.shared.presentation.components.common.RhythmGroupedMenuContent
import chromahub.rhythm.app.shared.presentation.components.common.RhythmMenuItem
import chromahub.rhythm.app.shared.presentation.components.icons.Icon
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import chromahub.rhythm.app.ui.theme.ActiveItemShape
import chromahub.rhythm.app.util.HapticType
import chromahub.rhythm.app.util.HapticUtils
import kotlinx.coroutines.delay
import kotlin.math.abs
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

    var showContent by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(ContentEntranceDelayMs)
        showContent = true
    }
    val contentAlpha by animateFloatAsState(
        targetValue = if (showContent) 1f else 0f,
        animationSpec = tween(durationMillis = ContentEntranceAlphaDurationMs),
        label = "karaokeContentAlpha"
    )
    val contentOffset by animateFloatAsState(
        targetValue = if (showContent) 0f else ContentEntranceOffsetPx,
        animationSpec = tween(durationMillis = ContentEntranceOffsetDurationMs),
        label = "karaokeContentOffset"
    )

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
                    // Match EqualizerScreen by keeping the toggle hit target on the switch itself;
                    // TunerAnimatedSwitch already triggers its own HapticUtils tick on press.
                    TunerAnimatedSwitch(
                        checked = uiState.enabled,
                        onCheckedChange = { wantEnabled ->
                            if (wantEnabled && !uiState.isReadyToEnable) {
                                modelExpanded = true
                                modelHighlightToken++
                            } else {
                                activeController.setEnabled(wantEnabled)
                            }
                        },
                        enabled = !uiState.isHydrating
                    )
                }
            }
        }
    ) { modifier ->
        // Match EqualizerScreen's LazyColumn entrance alpha/offset cadence while keeping the
        // opaque background behind the transformed content during the slide-up route transition.
        LazyColumn(
            contentPadding = PaddingValues(
                bottom = 24.dp + LocalMiniPlayerPadding.current.calculateBottomPadding()
            ),
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .graphicsLayer {
                    alpha = contentAlpha
                    translationY = contentOffset
                }
                .padding(horizontal = 24.dp)
        ) {
            item(key = "karaoke_mix_controls") {
                AnimatedVisibility(
                    visible = uiState.enabled,
                    enter = fadeIn() + expandVertically(expandFrom = Alignment.Bottom),
                    exit = fadeOut() + shrinkVertically(shrinkTowards = Alignment.Bottom)
                ) {
                    // Keep the 24.dp clearance inside AnimatedVisibility (matching
                    // PerformanceSettingsScreen's top=0 LazyColumn + inner Spacer(24.dp) pattern):
                    // while expanding/collapsing, the card glides through CollapsibleHeaderScreen's
                    // static 0..24.dp fade flush beneath the header pill, and once settled it rests
                    // cleanly at y = 24.dp with zero top fade.
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Spacer(modifier = Modifier.height(HeaderBlendClearance))
                        KaraokeMixCard(
                            uiState = uiState,
                            onPreviewBlend = activeController::previewBlend,
                            onCommitBlend = activeController::commitBlend,
                            onResetBlend = activeController::resetBlend
                        )
                    }
                }
            }

            item(key = "karaoke_model_section") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Matches both HeaderBlendClearance (when Karaoke is off) and the 24.dp gap
                    // between headerless card groups in RhythmStatsScreen (when expanded).
                    Spacer(modifier = Modifier.height(SectionSpacing))
                    KaraokeCollapsibleSection(
                        icon = MaterialSymbolIcon("memory", filled = true),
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
}

@Composable
private fun KaraokeMixCard(
    uiState: KaraokeUiState,
    onPreviewBlend: (Float) -> Unit,
    onCommitBlend: (Float) -> Unit,
    onResetBlend: () -> Unit
) {
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    var sliderBlend by remember {
        mutableFloatStateOf(KaraokeMixCurve.sanitizeBlend(uiState.liveBlend))
    }
    LaunchedEffect(uiState.liveBlend) {
        sliderBlend = KaraokeMixCurve.sanitizeBlend(uiState.liveBlend)
    }
    val signedBlend = (sliderBlend * 200f) - 100f
    val sliderCd = stringResource(R.string.karaoke_mix_slider_cd)
    val resetCd = stringResource(R.string.karaoke_mix_reset_cd)
    // Shared by the invisible center tap zone and its accessibility action so both keep the
    // haptic and reset behaviour of the removed standalone reset button.
    val resetMix = {
        HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.MEDIUM)
        sliderBlend = KaraokeMixCurve.DEFAULT_BLEND
        onResetBlend()
    }
    val latestResetMix by rememberUpdatedState(resetMix)
    val mixStateDescription = mixAccessibilityStateDescription(sliderBlend)
    val statusLine = expandedStatusLineText(uiState)

    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        shape = RoundedCornerShape(CardCornerRadius),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            // Keep Vocals on the left and Accompaniment on the right to match the 0f..1f slider in RTL locales.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (uiState.isUnsupportedTrack) UnsupportedSliderAlpha else 1f)
                ) {
                    // Reuse Rhythm's audio tuning CookieHorizontalSlider mapped to -100..100 so
                    // its zero-center tick, center snap, and 2% gain resolution stay intact.
                    // A square overlay matching the slider height is centered over the track; taps
                    // inside it reset the mix, while its passive gesture observer leaves drags to
                    // the slider underneath.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(MixSliderHeight)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    // Observe only: the slider underneath may consume the press,
                                    // so the down must not require an unconsumed change.
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val centerX = size.width / 2f
                                    val halfSide = size.height / 2f
                                    val downInCenterSquare =
                                        abs(down.position.x - centerX) <= halfSide &&
                                            down.position.y in 0f..size.height.toFloat()
                                    if (!downInCenterSquare) {
                                        return@awaitEachGesture
                                    }
                                    val touchSlop = viewConfiguration.touchSlop
                                    var movedBeyondSlop = false
                                    var released = false
                                    while (true) {
                                        // Final pass so the reset lands after the slider's own
                                        // tap handling already moved the thumb for this press.
                                        val event = awaitPointerEvent(PointerEventPass.Final)
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                            ?: break
                                        if ((change.position - down.position).getDistance() > touchSlop) {
                                            movedBeyondSlop = true
                                        }
                                        if (!change.pressed) {
                                            released = true
                                            break
                                        }
                                    }
                                    if (released && !movedBeyondSlop) {
                                        latestResetMix()
                                    }
                                }
                            }
                    ) {
                        CookieHorizontalSlider(
                            value = signedBlend,
                            onValueChange = { signed ->
                                val blend = ((signed + 100f) / 200f).coerceIn(
                                    KaraokeMixCurve.PURE_VOCAL_BLEND,
                                    KaraokeMixCurve.PURE_ACCOMP_BLEND
                                )
                                sliderBlend = blend
                                onPreviewBlend(blend)
                            },
                            onValueChangeFinished = { onCommitBlend(sliderBlend) },
                            valueRange = -100f..100f,
                            step = MixSliderStep,
                            activeTrackColor = MaterialTheme.colorScheme.primary,
                            inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            thumbColor = MaterialTheme.colorScheme.onPrimary,
                            showCenterMarker = true,
                            centerAnchored = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(MixSliderHeight)
                                .semantics {
                                    contentDescription = sliderCd
                                    stateDescription = mixStateDescription
                                    progressBarRangeInfo = ProgressBarRangeInfo(
                                        current = sliderBlend,
                                        range = KaraokeMixCurve.PURE_VOCAL_BLEND..KaraokeMixCurve.PURE_ACCOMP_BLEND
                                    )
                                    setProgress { target ->
                                        val clamped = KaraokeMixCurve.sanitizeBlend(target)
                                        sliderBlend = clamped
                                        onPreviewBlend(clamped)
                                        onCommitBlend(clamped)
                                        true
                                    }
                                    // The visible reset button is gone; keep its action
                                    // reachable for accessibility services.
                                    customActions = listOf(
                                        CustomAccessibilityAction(resetCd) {
                                            latestResetMix()
                                            true
                                        }
                                    )
                                }
                        )
                    }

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
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f)
                        )

                        Text(
                            text = stringResource(R.string.karaoke_mix_accompaniment),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.End,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Always reserve a single bodySmall line so the card height stays fixed between
            // initial expansion (when phase is briefly null) and the first status/load update.
            Text(
                text = statusLine ?: " ",
                minLines = 1,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .then(if (statusLine == null) Modifier.clearAndSetSemantics {} else Modifier)
            )
        }
    }
}

@Composable
private fun KaraokeCollapsibleSection(
    icon: MaterialSymbolIcon,
    title: String,
    summary: String,
    expanded: Boolean,
    highlightToken: Int,
    onToggleExpanded: () -> Unit,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val hapticFeedback = LocalHapticFeedback.current
    val iconPalette = getIconPalette(icon)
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
                .clickable {
                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                    onToggleExpanded()
                }
                .semantics { stateDescription = stateLabel }
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = iconPalette.container
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconPalette.tint,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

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
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            Icon(
                imageVector = RhythmIcons.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(arrowRotation)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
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
    val hapticFeedback = LocalHapticFeedback.current
    var sourceMode by remember { mutableStateOf(KaraokeModelSourceMode.OFFICIAL_URL) }
    // Remember the last URL mode so the field keeps its text during AnimatedVisibility exit to LOCAL_FILE.
    var lastUrlMode by remember { mutableStateOf(KaraokeModelSourceMode.OFFICIAL_URL) }
    // Keep separate TextFieldStates so switching away from the official URL cannot race stale text into custom input.
    val officialUrlState = rememberTextFieldState(initialText = KaraokeModelSpec.PRIMARY_URL)
    val customUrlState = rememberTextFieldState()
    LaunchedEffect(customUrlState) {
        snapshotFlow { customUrlState.text.toString() }.collect { input ->
            // Strip line breaks from pasted URLs while keeping a fixed wrapped 3-line display box.
            val sanitized = input.replace("\n", "").replace("\r", "")
            if (sanitized != input) {
                customUrlState.setTextAndPlaceCursorAtEnd(sanitized)
            }
        }
    }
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
                RhythmDetailActionButtonFullWidth(
                    onClick = {
                        HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.HEAVY)
                        onDeleteModel()
                    },
                    type = RhythmButtonType.Tonal,
                    height = ActionButtonHeight,
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    icon = RhythmIcons.Delete,
                    iconSize = 18.dp,
                    text = stringResource(R.string.karaoke_model_action_delete_current),
                    textStyle = MaterialTheme.typography.labelLarge
                )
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
            val total = transfer.totalBytes
            val fraction = if (total != null && total > 0L) {
                (transfer.downloadedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(labelRes),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (fraction != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${(fraction * 100f).roundToInt()}%",
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            if (fraction != null) {
                LinearWavyProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                )
            } else {
                LinearWavyProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                )
            }
            RhythmDetailActionButtonFullWidth(
                onClick = {
                    HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.MEDIUM)
                    onCancelTransfer()
                },
                type = RhythmButtonType.Tonal,
                height = ActionButtonHeight,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
                icon = RhythmIcons.Close,
                iconSize = 18.dp,
                text = stringResource(R.string.karaoke_model_action_cancel),
                textStyle = MaterialTheme.typography.labelLarge
            )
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
        val trimmedCustomUrl = customUrlState.text.toString().trim()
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
                    RhythmGroupedInputCard(
                        state = if (isOfficialUrl) officialUrlState else customUrlState,
                        label = stringResource(
                            if (isOfficialUrl) {
                                R.string.karaoke_model_source_official_url
                            } else {
                                R.string.karaoke_model_source_custom_url
                            }
                        ),
                        placeholder = stringResource(R.string.karaoke_model_url_hint),
                        icon = RhythmIcons.Link,
                        index = 0,
                        totalCount = 1,
                        readOnly = isOfficialUrl,
                        lineLimits = TextFieldLineLimits.MultiLine(
                            minHeightInLines = UrlFieldFixedLines,
                            maxHeightInLines = UrlFieldFixedLines
                        ),
                        textStyle = MaterialTheme.typography.bodySmall,
                        shape = RoundedCornerShape(InputFieldCornerRadius),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        horizontalPadding = 16.dp,
                        verticalPadding = 12.dp,
                        fieldSpacing = 12.dp,
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done
                    )
                    Spacer(Modifier.height(12.dp))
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
            val actionType = if (uiState.isModelReady) RhythmButtonType.Tonal else RhythmButtonType.Filled
            val trailingInteractionSource = remember { MutableInteractionSource() }
            val isTrailingPressed by trailingInteractionSource.collectIsPressedAsState()
            val innerCorner = ActionButtonHeight * 0.3f
            val trailingOuterCorner by animateDpAsState(
                targetValue = if (isTrailingPressed || sourceMenuExpanded) innerCorner else ActionButtonHeight / 2,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium
                ),
                label = "karaokeModelSourceCorner"
            )
            val trailingContainerColor by animateColorAsState(
                targetValue = when {
                    sourceMenuExpanded -> MaterialTheme.colorScheme.primaryContainer
                    actionType == RhythmButtonType.Filled -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.secondaryContainer
                },
                label = "karaokeModelSourceBg"
            )
            val trailingContentColor by animateColorAsState(
                targetValue = when {
                    sourceMenuExpanded -> MaterialTheme.colorScheme.onPrimaryContainer
                    actionType == RhythmButtonType.Filled -> MaterialTheme.colorScheme.onPrimary
                    else -> MaterialTheme.colorScheme.onSecondaryContainer
                },
                label = "karaokeModelSourceFg"
            )
            val menuArrowRotation by animateFloatAsState(
                targetValue = if (sourceMenuExpanded) 180f else 0f,
                label = "karaokeModelSourceMenuArrow"
            )
            val selectSourceMode: (KaraokeModelSourceMode) -> Unit = { mode ->
                if (mode != sourceMode) {
                    focusManager.clearFocus()
                    if (mode != KaraokeModelSourceMode.LOCAL_FILE) {
                        customUrlState.clearText()
                        lastUrlMode = mode
                    }
                    sourceMode = mode
                }
                sourceMenuExpanded = false
            }
            val sourceMenuItems = listOf(
                RhythmMenuItem(
                    title = stringResource(R.string.karaoke_model_source_official_url),
                    icon = RhythmIcons.Download,
                    iconContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    isSelected = sourceMode == KaraokeModelSourceMode.OFFICIAL_URL,
                    onClick = { selectSourceMode(KaraokeModelSourceMode.OFFICIAL_URL) }
                ),
                RhythmMenuItem(
                    title = stringResource(R.string.karaoke_model_source_custom_url),
                    icon = RhythmIcons.Link,
                    iconContainerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    isSelected = sourceMode == KaraokeModelSourceMode.CUSTOM_URL,
                    onClick = { selectSourceMode(KaraokeModelSourceMode.CUSTOM_URL) }
                ),
                RhythmMenuItem(
                    title = stringResource(R.string.karaoke_model_source_local_file),
                    icon = RhythmIcons.Folder,
                    iconContainerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    isSelected = sourceMode == KaraokeModelSourceMode.LOCAL_FILE,
                    onClick = { selectSourceMode(KaraokeModelSourceMode.LOCAL_FILE) }
                )
            )

            RhythmGroupedButton(
                modifier = Modifier.fillMaxWidth(),
                size = RhythmButtonSize.Large
            ) {
                RhythmDetailActionButton(
                    onClick = {
                        HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.MEDIUM)
                        when (sourceMode) {
                            KaraokeModelSourceMode.OFFICIAL_URL -> onDownloadOfficial()
                            KaraokeModelSourceMode.CUSTOM_URL -> onDownloadFromUrl(trimmedCustomUrl)
                            KaraokeModelSourceMode.LOCAL_FILE -> onImportFile()
                        }
                    },
                    type = actionType,
                    height = ActionButtonHeight,
                    isFirst = true,
                    isLast = false,
                    enabled = leadingEnabled,
                    icon = if (sourceMode == KaraokeModelSourceMode.LOCAL_FILE) {
                        RhythmIcons.Folder
                    } else {
                        RhythmIcons.Download
                    },
                    iconSize = 18.dp,
                    text = stringResource(leadingLabelRes),
                    textStyle = MaterialTheme.typography.labelLarge
                )

                Box {
                    Surface(
                        onClick = {
                            HapticUtils.performHapticFeedback(context, hapticFeedback, HapticType.LIGHT)
                            sourceMenuExpanded = !sourceMenuExpanded
                        },
                        interactionSource = trailingInteractionSource,
                        shape = RoundedCornerShape(
                            topStart = innerCorner,
                            bottomStart = innerCorner,
                            topEnd = trailingOuterCorner,
                            bottomEnd = trailingOuterCorner
                        ),
                        color = trailingContainerColor,
                        contentColor = trailingContentColor,
                        modifier = Modifier
                            .width(52.dp)
                            .height(ActionButtonHeight)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = RhythmIcons.ExpandMore,
                                contentDescription = stringResource(R.string.karaoke_model_source_menu_cd),
                                modifier = Modifier
                                    .size(20.dp)
                                    .graphicsLayer { rotationZ = menuArrowRotation }
                            )
                        }
                    }

                    // Match EqualizerScreen's overflow menu styling (default shadow, no stroke,
                    // 20.dp container, RhythmGroupedMenuContent rows).
                    DropdownMenu(
                        expanded = sourceMenuExpanded,
                        onDismissRequest = { sourceMenuExpanded = false },
                        modifier = Modifier
                            .widthIn(min = 220.dp)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(4.dp),
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        RhythmGroupedMenuContent(items = sourceMenuItems)
                    }
                }
            }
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

private val HeaderBlendClearance = 24.dp
private val SectionSpacing = 24.dp
private val CardCornerRadius = 24.dp
private val InputFieldCornerRadius = 16.dp
private val ActionButtonHeight = 48.dp
private val MixSliderHeight = 36.dp
private const val MixSliderStep = 2f
private const val UnsupportedSliderAlpha = 0.45f
private const val ContentEntranceDelayMs = 50L
private const val ContentEntranceAlphaDurationMs = 400
private const val ContentEntranceOffsetDurationMs = 450
private const val ContentEntranceOffsetPx = 30f
private const val HighlightOverlayMaxAlpha = 0.12f
private const val InitialHighlightDelayMs = 180L
private const val HighlightFadeInDurationMs = 150
private const val HighlightHoldDurationMs = 120L
private const val HighlightFadeOutDurationMs = 360
private const val UrlFieldFixedLines = 3
private const val UrlFieldFadeInDurationMs = 180
private const val UrlFieldFadeOutDurationMs = 140
private const val UrlFieldExpandDurationMs = 220
