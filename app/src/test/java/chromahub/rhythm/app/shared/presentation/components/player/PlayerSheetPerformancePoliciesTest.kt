/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.components.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSheetPerformancePoliciesTest {

    @Test
    fun compositionPolicy_staysIdleWhenNeverExpandedAndCollapsed() {
        assertFalse(
            FullPlayerCompositionPolicy.shouldComposeExpandedContent(
                expansionFraction = 0f,
                isExpanded = false,
                wasPreviouslyExpanded = false
            )
        )
        assertTrue(
            FullPlayerCompositionPolicy.shouldComposeExpandedContent(
                expansionFraction = 0.05f,
                isExpanded = false,
                wasPreviouslyExpanded = false
            )
        )
        assertTrue(
            FullPlayerCompositionPolicy.shouldComposeExpandedContent(
                expansionFraction = 0f,
                isExpanded = true,
                wasPreviouslyExpanded = false
            )
        )
    }

    @Test
    fun runtimePolicy_disablesAmbientBackdropEffectsWhileCollapsed() {
        assertFalse(
            FullPlayerRuntimePolicy.shouldRunAmbientEffects(
                backdropEnabled = true,
                isSheetVisible = false,
                swipeToDismissEnabled = false
            )
        )
        assertTrue(
            FullPlayerRuntimePolicy.shouldRunAmbientEffects(
                backdropEnabled = true,
                isSheetVisible = true,
                swipeToDismissEnabled = false
            )
        )
    }

    @Test
    fun sheetAlphaAndStaggerCurves_remainMonotonicWithinUnitInterval() {
        assertEquals(1f, FullPlayerCompositionPolicy.miniPlayerAlpha(0f), 0.0001f)
        assertEquals(0f, FullPlayerCompositionPolicy.miniPlayerAlpha(0.25f), 0.0001f)
        assertEquals(0f, FullPlayerCompositionPolicy.expandedPlayerAlpha(0.20f), 0.0001f)
        assertEquals(1f, FullPlayerCompositionPolicy.expandedPlayerAlpha(1f), 0.0001f)
        assertEquals(0f, FullPlayerCompositionPolicy.staggeredFraction(0.1f, startOffset = 0.2f), 0.0001f)
        assertEquals(1f, FullPlayerCompositionPolicy.staggeredFraction(1f, startOffset = 0.5f), 0.0001f)
    }

    @Test
    fun gesturePolicy_doesNotDismissOnDownwardFlickAboveCollapsedOffset() {
        val action = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 1500f,
            dragStartOffset = 2000f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 2400f,
            canSwipeDismissMiniPlayer = true,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )

        assertEquals(CollapsedSheetDragAction.SETTLE_COLLAPSED, action)
    }

    @Test
    fun gesturePolicy_doesNotDismissWhenDragStartedDuringCollapseSpring() {
        val action = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 2160f,
            dragStartOffset = 600f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 2500f,
            canSwipeDismissMiniPlayer = true,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )

        assertEquals(CollapsedSheetDragAction.SETTLE_COLLAPSED, action)
    }

    @Test
    fun gesturePolicy_dismissesOnDeliberateDownwardDragOrFlingFromCollapsed() {
        val draggedDismiss = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 2130f,
            dragStartOffset = 2000f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 100f,
            canSwipeDismissMiniPlayer = true,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )
        assertEquals(CollapsedSheetDragAction.DISMISS, draggedDismiss)

        val flungDismiss = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 2060f,
            dragStartOffset = 1980f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 1500f,
            canSwipeDismissMiniPlayer = true,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )
        assertEquals(CollapsedSheetDragAction.DISMISS, flungDismiss)

        // Small downward jitter velocity right at collapsedOffset must not dismiss.
        val jitterSettle = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 2010f,
            dragStartOffset = 2000f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 1500f,
            canSwipeDismissMiniPlayer = true,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )
        assertEquals(CollapsedSheetDragAction.SETTLE_COLLAPSED, jitterSettle)
    }

    @Test
    fun gesturePolicy_respectsMiniPlayerSwipeDismissSettingAndClampsOffsets() {
        val disabledDismiss = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 2200f,
            dragStartOffset = 2000f,
            collapsedOffset = 2000f,
            velocityPxPerSec = 2000f,
            canSwipeDismissMiniPlayer = false,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )
        assertEquals(CollapsedSheetDragAction.SETTLE_COLLAPSED, disabledDismiss)

        // Upward expand still works when mini-player swipe-to-dismiss is disabled.
        val expandAction = PlayerSheetGesturePolicy.resolveCollapsedDragAction(
            currentOffset = 1300f,
            dragStartOffset = 2000f,
            collapsedOffset = 2000f,
            velocityPxPerSec = -200f,
            canSwipeDismissMiniPlayer = false,
            dismissDistancePx = 120f,
            velocityDismissMinOffsetPx = 48f,
            dismissStartTolerancePx = 72f
        )
        assertEquals(CollapsedSheetDragAction.EXPAND, expandAction)

        assertEquals(
            2000f,
            PlayerSheetGesturePolicy.clampDragOffset(
                candidateOffset = 2150f,
                expandedOffset = 0f,
                collapsedOffset = 2000f,
                screenHeightPx = 2400f,
                isExpanded = false,
                canSwipeDismissMiniPlayer = false
            ),
            0.0001f
        )
        assertEquals(
            2150f,
            PlayerSheetGesturePolicy.clampDragOffset(
                candidateOffset = 2150f,
                expandedOffset = 0f,
                collapsedOffset = 2000f,
                screenHeightPx = 2400f,
                isExpanded = false,
                canSwipeDismissMiniPlayer = true
            ),
            0.0001f
        )
        assertEquals(
            2000f,
            PlayerSheetGesturePolicy.clampDragOffset(
                candidateOffset = 2150f,
                expandedOffset = 0f,
                collapsedOffset = 2000f,
                screenHeightPx = 2400f,
                isExpanded = true,
                canSwipeDismissMiniPlayer = true
            ),
            0.0001f
        )
    }
}
