/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.components.common

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Reusable swipe-to-dismiss top floating status banner matching Rhythm's library-scan chip style.
 * Supports flinging upward, left, or right past `80.dp` to dismiss.
 */
@Composable
fun TopFloatingBanner(
    visible: Boolean,
    title: String,
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    resetKey: Any? = visible,
    maxMessageLines: Int = 2,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    leadingContent: @Composable () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val swipeOffsetX = remember { Animatable(0f) }
    val swipeOffsetY = remember { Animatable(0f) }
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 80.dp.toPx() }

    val defaultExit = remember {
        fadeOut(animationSpec = tween(300)) + slideOutVertically(targetOffsetY = { -it })
    }
    var exitTransition by remember { mutableStateOf(defaultExit) }

    // Key on resetKey so a new banner replacing a partially swiped or dismissed one snaps back to center.
    LaunchedEffect(visible, resetKey) {
        if (visible) {
            swipeOffsetX.snapTo(0f)
            swipeOffsetY.snapTo(0f)
            exitTransition = defaultExit
        }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(500)) + slideInVertically(initialOffsetY = { -it }),
        exit = exitTransition,
        modifier = modifier
    ) {
        val swipeFraction = remember(swipeOffsetX.value, swipeOffsetY.value) {
            val maxDist = swipeThresholdPx * 1.5f
            val dist = maxOf(abs(swipeOffsetX.value), abs(swipeOffsetY.value))
            (dist / maxDist).coerceIn(0f, 1f)
        }
        val chipAlpha = (1f - swipeFraction).coerceIn(0f, 1f)
        val chipScale = (1f - swipeFraction * 0.1f).coerceIn(0.9f, 1f)

        Surface(
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .graphicsLayer {
                    translationX = swipeOffsetX.value
                    translationY = swipeOffsetY.value
                    alpha = chipAlpha
                    scaleX = chipScale
                    scaleY = chipScale
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = {
                            val x = swipeOffsetX.value
                            val y = swipeOffsetY.value
                            if (y < -swipeThresholdPx) {
                                coroutineScope.launch {
                                    exitTransition = fadeOut(animationSpec = tween(200)) +
                                        slideOutVertically(targetOffsetY = { -it })
                                    swipeOffsetY.animateTo(-500f, tween(200))
                                    currentOnDismiss()
                                }
                            } else if (abs(x) > swipeThresholdPx) {
                                coroutineScope.launch {
                                    exitTransition = if (x > 0) {
                                        fadeOut(animationSpec = tween(200)) +
                                            slideOutHorizontally(targetOffsetX = { it })
                                    } else {
                                        fadeOut(animationSpec = tween(200)) +
                                            slideOutHorizontally(targetOffsetX = { -it })
                                    }
                                    val targetX = if (x > 0) 1000f else -1000f
                                    swipeOffsetX.animateTo(targetX, tween(200))
                                    currentOnDismiss()
                                }
                            } else {
                                coroutineScope.launch {
                                    launch {
                                        swipeOffsetX.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                    launch {
                                        swipeOffsetY.animateTo(0f, spring(stiffness = Spring.StiffnessMedium))
                                    }
                                }
                            }
                        },
                        onDragCancel = {
                            coroutineScope.launch {
                                launch { swipeOffsetX.animateTo(0f, spring()) }
                                launch { swipeOffsetY.animateTo(0f, spring()) }
                            }
                        }
                    ) { change, dragAmount ->
                        change.consume()
                        coroutineScope.launch {
                            swipeOffsetX.snapTo(swipeOffsetX.value + dragAmount.x)
                            swipeOffsetY.snapTo((swipeOffsetY.value + dragAmount.y).coerceAtMost(50f))
                        }
                    }
                },
            shape = RoundedCornerShape(22.dp),
            color = containerColor,
            tonalElevation = 4.dp,
            shadowElevation = 8.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier.size(34.dp),
                    contentAlignment = Alignment.Center
                ) {
                    leadingContent()
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        color = contentColor.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = maxMessageLines,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
