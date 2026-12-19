/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.components.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun RhythmTapTonalButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    enabled: Boolean = true,
    icon: @Composable (() -> Unit)? = null,
    text: String? = null,
    content: @Composable RowScope.() -> Unit = {}
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    var isTapped by remember { mutableStateOf(false) }
    val visualActive = isPressed || isTapped

    val animScale by animateFloatAsState(
        targetValue = if (visualActive && enabled) 0.94f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "tapTonalScale"
    )

    val animElevation by animateDpAsState(
        targetValue = if (visualActive && enabled) 1.dp else 3.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "tapTonalElev"
    )

    Surface(
        onClick = {
            if (enabled) {
                scope.launch {
                    isTapped = true
                    delay(120)
                    isTapped = false
                }
                onClick()
            }
        },
        modifier = modifier.graphicsLayer { scaleX = animScale; scaleY = animScale },
        enabled = enabled,
        shape = RoundedCornerShape(22.dp),
        color = colors.containerColor,
        contentColor = colors.contentColor,
        tonalElevation = animElevation,
        shadowElevation = animElevation,
        interactionSource = interactionSource
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (icon != null) {
                icon()
                Spacer(Modifier.width(8.dp))
            }
            if (text != null) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
            content()
        }
    }
}

@Composable
fun RhythmControlButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(50),
    containerColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    size: Dp = 56.dp,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var isTapped by remember { mutableStateOf(false) }
    val visualActive = isPressed || isTapped
    val animScale by animateFloatAsState(
        targetValue = if (visualActive && enabled) 0.92f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "ctrlBtnScale"
    )

    val animCorner by animateDpAsState(
        targetValue = if (visualActive && enabled) 16.dp else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "ctrlBtnCorner"
    )

    val pressedBg = lerp(containerColor, Color.Black, 0.18f)
    val animBg by animateColorAsState(
        targetValue = if (visualActive && enabled) pressedBg else containerColor,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "ctrlBtnBg"
    )

    val resolvedShape = if (shape is RoundedCornerShape) {
        RoundedCornerShape(if (visualActive && enabled) (size / 2 - animCorner) else size / 2)
    } else {
        shape
    }

    Surface(
        onClick = {
            if (enabled) {
                scope.launch {
                    isTapped = true
                    delay(120)
                    isTapped = false
                }
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            }
        },
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = animScale
                scaleY = animScale
            },
        shape = resolvedShape,
        color = animBg,
        contentColor = contentColor,
        interactionSource = interactionSource
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@Composable
fun RhythmPlayButton(
    isPlaying: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showBuffering: Boolean = false,
    size: Dp = 64.dp,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    sliderMode: Boolean = false,
    sliderBlend: Float = 0.5f,
    sliderTrackColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f),
    sliderTrackIconColor: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
    onVocalEndpointClick: (() -> Unit)? = null,
    onAccompanimentEndpointClick: (() -> Unit)? = null,
    onBlendDragStart: () -> Unit = {},
    onBlendPreview: (Float) -> Unit = {},
    onBlendDragEnd: (Float) -> Unit = {},
    onBlendDragCancel: () -> Unit = {},
    onBlendSnapHaptic: () -> Unit = {}
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var isTapped by remember { mutableStateOf(false) }
    val visualActive = isPressed || isTapped

    val animCorner by animateDpAsState(
        targetValue = if (visualActive) 18.dp else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "playBtnCorner"
    )
    // The track slot (Surface shape), the fill capsule and the endpoint icon clip all use this
    // animated radius so pressing the button keeps every layer's corner morph in sync.
    val buttonCornerRadius = (size / 2 - animCorner).coerceAtLeast(0.dp)
    val buttonShape = RoundedCornerShape(buttonCornerRadius)

    // Slider visual state mirrors the Material play button: transitions ease out over the play
    // expansion spring's first overshoot peak, while drag feedback bypasses the animation.
    // Mode entry and endpoint clicks use a bouncy spring so the fill briefly retracts further
    // than its target (allowed to intrude into the reserved label capsule) and settles back.
    val sliderMotionDurationMs = PlayExpansionOvershootPeakMs
    val sliderBlendAnim = remember { Animatable(0.5f) }
    var isSliderDragging by remember { mutableStateOf(false) }
    var dragPresentationActive by remember { mutableStateOf(false) }
    var dragBlendOverride by remember { mutableStateOf<Float?>(null) }
    val visualBlend = dragBlendOverride ?: sliderBlendAnim.value
    LaunchedEffect(sliderMode, sliderBlend, dragPresentationActive) {
        val target = if (sliderMode) sliderBlend.coerceIn(0f, 1f) else 0.5f
        val isFullFillTarget = abs(target - 0.5f) < 0.0005f
        if (abs(sliderBlendAnim.value - target) < 0.0005f) {
            sliderBlendAnim.snapTo(target)
        } else if (sliderMode && !dragPresentationActive && !isFullFillTarget) {
            sliderBlendAnim.animateTo(
                targetValue = target,
                animationSpec = spring(
                    dampingRatio = 0.4f,
                    stiffness = Spring.StiffnessMedium
                )
            )
        } else {
            sliderBlendAnim.animateTo(
                targetValue = target,
                animationSpec = tween(
                    durationMillis = sliderMotionDurationMs,
                    easing = EaseOut
                )
            )
        }
    }
    LaunchedEffect(isSliderDragging, sliderBlend) {
        val override = dragBlendOverride
        if (!isSliderDragging && override != null) {
            if (abs(sliderBlend - override) < 0.001f) {
                delay(sliderMotionDurationMs.toLong())
            }
            if (!isSliderDragging) {
                dragBlendOverride = null
                dragPresentationActive = false
            }
        }
    }

    // The central always-filled capsule is sized from the longer of "Play"/"Pause" plus a fixed
    // horizontal margin so the label never leaves the fill's minimum covered region.
    val baseTextStyle = MaterialTheme.typography.headlineMedium
    val playButtonTextStyle = remember(baseTextStyle) {
        baseTextStyle.copy(fontWeight = FontWeight.Bold)
    }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val coreTextWidth = remember(playButtonTextStyle, density) {
        with(density) {
            maxOf(
                textMeasurer.measure(
                    text = "Play",
                    style = playButtonTextStyle,
                    maxLines = 1,
                    softWrap = false
                ).size.width,
                textMeasurer.measure(
                    text = "Pause",
                    style = playButtonTextStyle,
                    maxLines = 1,
                    softWrap = false
                ).size.width
            ).toDp()
        }
    }
    val coreCapsuleWidth = coreTextWidth + 48.dp
    val coreCapsulePx = with(density) { coreCapsuleWidth.toPx() }
    val endpointIconSize = 18.dp * (size.value / 60f)

    // [widthPx, heightPx, downX, downSliderModeFlag]
    val hitGeometry = remember { floatArrayOf(0f, 0f, Float.NaN, 0f) }
    val latestCoreCapsulePx by rememberUpdatedState(coreCapsulePx)
    val latestSliderBlend by rememberUpdatedState(sliderBlend)
    val latestOnBlendDragStart by rememberUpdatedState(onBlendDragStart)
    val latestOnBlendPreview by rememberUpdatedState(onBlendPreview)
    val latestOnBlendDragEnd by rememberUpdatedState(onBlendDragEnd)
    val latestOnBlendDragCancel by rememberUpdatedState(onBlendDragCancel)
    val latestOnBlendSnapHaptic by rememberUpdatedState(onBlendSnapHaptic)
    // Attach the drag recognizer to the inner content box so it sits inside Surface's clickable
    // node; consuming drag moves there cancels the outer click before release.
    val gestureModifier = Modifier
        .onSizeChanged { measuredSize ->
            hitGeometry[0] = measuredSize.width.toFloat()
            hitGeometry[1] = measuredSize.height.toFloat()
        }
        .pointerInput(sliderMode) {
            awaitEachGesture {
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial
                )
                // Snapshot slider mode at pointer down so tapping while lyrics chrome is hidden
                // cannot turn the same press into a slider-mode gesture when controls reveal.
                hitGeometry[2] = down.position.x
                hitGeometry[3] = if (sliderMode) 1f else 0f
                if (!sliderMode) {
                    return@awaitEachGesture
                }
                // Full blend sweep spans the retractable distance outside the central label
                // capsule, matching the fill's available travel range.
                val dragWidthPx = (hitGeometry[0] - latestCoreCapsulePx).coerceAtLeast(1f)
                if (hitGeometry[0] <= 0f) {
                    return@awaitEachGesture
                }
                val startBlend = latestSliderBlend.coerceIn(0f, 1f)
                val startTrackFraction = sliderTrackFractionFromBlend(startBlend)
                var dragging = false
                var dragBlendValue = startBlend
                var lastPreviewBlend = startBlend
                var wasInSnap = sliderIsInNeutralSnapZone(startTrackFraction)
                var wasAtVocalEnd = startTrackFraction <= 0f
                var wasAtAccompanimentEnd = startTrackFraction >= 1f
                var completed = false
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (dragging) {
                                change.consume()
                                latestOnBlendDragEnd(dragBlendValue)
                                completed = true
                            }
                            break
                        }
                        if (!dragging) {
                            val dx = change.position.x - down.position.x
                            val dy = change.position.y - down.position.y
                            if (abs(dx) > viewConfiguration.touchSlop ||
                                abs(dy) > viewConfiguration.touchSlop
                            ) {
                                if (abs(dx) > abs(dy)) {
                                    dragging = true
                                    isSliderDragging = true
                                    dragPresentationActive = true
                                    dragBlendOverride = startBlend
                                    latestOnBlendDragStart()
                                } else {
                                    // Vertical scroll wins; leave the gesture unconsumed.
                                    break
                                }
                            }
                        }
                        if (dragging) {
                            change.consume()
                            val dx = change.position.x - down.position.x
                            val trackFraction =
                                (startTrackFraction + dx / dragWidthPx).coerceIn(0f, 1f)
                            val inSnap = sliderIsInNeutralSnapZone(trackFraction)
                            val atVocalEnd = trackFraction <= 0f
                            val atAccompanimentEnd = trackFraction >= 1f
                            if ((inSnap && !wasInSnap) ||
                                (atVocalEnd && !wasAtVocalEnd) ||
                                (atAccompanimentEnd && !wasAtAccompanimentEnd)
                            ) {
                                latestOnBlendSnapHaptic()
                            }
                            wasInSnap = inSnap
                            wasAtVocalEnd = atVocalEnd
                            wasAtAccompanimentEnd = atAccompanimentEnd
                            val snapped = sliderBlendFromTrackFraction(trackFraction)
                            if (abs(snapped - lastPreviewBlend) > 0.0001f) {
                                lastPreviewBlend = snapped
                                dragBlendValue = snapped
                                dragBlendOverride = snapped
                                latestOnBlendPreview(snapped)
                            }
                        }
                    }
                } finally {
                    if (dragging) {
                        if (!completed) {
                            latestOnBlendDragCancel()
                            dragBlendOverride = null
                            dragPresentationActive = false
                        }
                        isSliderDragging = false
                    }
                }
            }
        }

    Surface(
        onClick = {
            scope.launch {
                isTapped = true
                delay(120)
                isTapped = false
            }
            val buttonWidthPx = hitGeometry[0]
            val buttonHeightPx = hitGeometry[1]
            val tapX = hitGeometry[2]
            val downSliderMode = hitGeometry[3] == 1f
            hitGeometry[2] = Float.NaN
            hitGeometry[3] = 0f
            val endpointIconPx = with(density) { endpointIconSize.toPx() }
            val radiusPx = buttonHeightPx / 2f
            // Extend each endpoint hit zone inward by one additional icon width.
            val leftZoneEnd = radiusPx + endpointIconPx * (3f / 8f + 1f)
            val rightZoneStart = buttonWidthPx - radiusPx - endpointIconPx * (3f / 8f + 1f)
            val hasTapPosition = downSliderMode && sliderMode &&
                buttonWidthPx > 0f && !tapX.isNaN()
            when {
                hasTapPosition && tapX <= leftZoneEnd && onVocalEndpointClick != null ->
                    onVocalEndpointClick.invoke()
                hasTapPosition && tapX >= rightZoneStart &&
                    onAccompanimentEndpointClick != null ->
                    onAccompanimentEndpointClick.invoke()
                else -> {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onClick()
                }
            }
        },
        modifier = modifier.height(size),
        shape = buttonShape,
        color = sliderTrackColor,
        contentColor = contentColor,
        interactionSource = interactionSource
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().then(gestureModifier),
            contentAlignment = Alignment.Center
        ) {
            val buttonWidth = maxWidth
            val buttonHeight = maxHeight
            val maxFillRetract = ((buttonWidth - coreCapsuleWidth) / 2f).coerceAtLeast(0.dp)
            // Allow the spring overshoot to retract beyond the resting core boundary (up to a
            // bounded amount) before settling back out of the reserved label capsule.
            val fillRetractAmount = maxFillRetract *
                (abs(visualBlend - 0.5f) * 2f).coerceIn(0f, 1.5f)
            val fillLeft = if (visualBlend > 0.5f) fillRetractAmount else 0.dp
            val fillRight = if (visualBlend < 0.5f) buttonWidth - fillRetractAmount else buttonWidth
            val fillIconTint = contentColor.copy(alpha = 0.3f)
            val endpointSlideDistancePx = with(density) {
                (buttonHeight / 2 + endpointIconSize * 3 / 8).roundToPx()
            }
            val endpointOffset = buttonHeight / 2 - endpointIconSize / 2 - endpointIconSize / 8
            val endpointIconTop = (buttonHeight - endpointIconSize) / 2f
            val rightEndpointIconLeft = buttonWidth - endpointOffset - endpointIconSize
            val vocalEndpointIcon = remember { MaterialSymbolIcon("record_voice_over", filled = true) }
            val accompanimentEndpointIcon = remember { MaterialSymbolIcon("piano", filled = true) }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val left = fillLeft.toPx()
                        val right = fillRight.toPx()
                        val corner = buttonCornerRadius.toPx()
                        drawRoundRect(
                            color = containerColor,
                            topLeft = Offset(left, 0f),
                            size = Size((right - left).coerceAtLeast(0f), this.size.height),
                            cornerRadius = CornerRadius(corner, corner)
                        )
                    }
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    if (showBuffering) {
                        PlaybackBufferingLoader(Modifier.size(40.dp), contentColor)
                    } else {
                        Text(
                            text = if (isPlaying) "Pause" else "Play",
                            style = playButtonTextStyle,
                            color = contentColor
                        )
                    }
                }

                AnimatedVisibility(
                    visible = sliderMode,
                    enter = fadeIn(animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut)) +
                        slideInHorizontally(
                            animationSpec = spring(
                                dampingRatio = 0.55f,
                                stiffness = Spring.StiffnessMedium
                            ),
                            initialOffsetX = { -endpointSlideDistancePx }
                        ),
                    exit = fadeOut(animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut)) +
                        slideOutHorizontally(
                            animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut),
                            targetOffsetX = { -endpointSlideDistancePx }
                        ),
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = endpointOffset)
                ) {
                    SliderEndpointIcon(
                        icon = vocalEndpointIcon,
                        iconSize = endpointIconSize,
                        iconLeft = endpointOffset,
                        iconTop = endpointIconTop,
                        fillLeft = fillLeft,
                        fillRight = fillRight,
                        buttonHeight = buttonHeight,
                        buttonRadius = buttonCornerRadius,
                        fillTint = fillIconTint,
                        trackTint = sliderTrackIconColor
                    )
                }

                AnimatedVisibility(
                    visible = sliderMode,
                    enter = fadeIn(animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut)) +
                        slideInHorizontally(
                            animationSpec = spring(
                                dampingRatio = 0.55f,
                                stiffness = Spring.StiffnessMedium
                            ),
                            initialOffsetX = { endpointSlideDistancePx }
                        ),
                    exit = fadeOut(animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut)) +
                        slideOutHorizontally(
                            animationSpec = tween(durationMillis = sliderMotionDurationMs, easing = EaseOut),
                            targetOffsetX = { endpointSlideDistancePx }
                        ),
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .offset(x = -endpointOffset)
                ) {
                    SliderEndpointIcon(
                        icon = accompanimentEndpointIcon,
                        iconSize = endpointIconSize,
                        iconLeft = rightEndpointIconLeft,
                        iconTop = endpointIconTop,
                        fillLeft = fillLeft,
                        fillRight = fillRight,
                        buttonHeight = buttonHeight,
                        buttonRadius = buttonCornerRadius,
                        fillTint = fillIconTint,
                        trackTint = sliderTrackIconColor
                    )
                }
            }
        }
    }
}

@Composable
fun RhythmCompactButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    var isTapped by remember { mutableStateOf(false) }
    val visualActive = isPressed || isTapped
    val pressedBg = lerp(containerColor, Color.Black, 0.18f)

    val animScale by animateFloatAsState(
        targetValue = if (visualActive && enabled) 0.90f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "compactBtnScale"
    )

    val animBg by animateColorAsState(
        targetValue = if (visualActive && enabled) pressedBg else containerColor,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "compactBtnBg"
    )

    val animCorner by animateDpAsState(
        targetValue = if (visualActive && enabled) 10.dp else 0.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "compactBtnCorner"
    )

    Surface(
        onClick = {
            if (enabled) {
                scope.launch {
                    isTapped = true
                    delay(120)
                    isTapped = false
                }
                onClick()
            }
        },
        modifier = modifier
            .size(size)
            .graphicsLayer {
                scaleX = animScale
                scaleY = animScale
            },
        shape = RoundedCornerShape(size / 2 - animCorner),
        color = animBg,
        contentColor = contentColor,
        interactionSource = interactionSource
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}

@Composable
fun RhythmPillButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonHeight: Dp = 44.dp,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    var isTapped by remember { mutableStateOf(false) }
    val visualActive = isPressed || isTapped
    val pressedBg = lerp(containerColor, Color.Black, 0.18f)

    val animScale by animateFloatAsState(
        targetValue = if (visualActive && enabled) 0.96f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "pillBtnScale"
    )

    val animBg by animateColorAsState(
        targetValue = if (visualActive && enabled) pressedBg else containerColor,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "pillBtnBg"
    )

    Surface(
        onClick = {
            if (enabled) {
                scope.launch {
                    isTapped = true
                    delay(120)
                    isTapped = false
                }
                onClick()
            }
        },
        modifier = modifier
            .height(buttonHeight)
            .graphicsLayer {
                scaleX = animScale
                scaleY = animScale
            },
        shape = RoundedCornerShape(buttonHeight / 2),
        color = animBg,
        contentColor = contentColor,
        interactionSource = interactionSource
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            content()
        }
    }
}
