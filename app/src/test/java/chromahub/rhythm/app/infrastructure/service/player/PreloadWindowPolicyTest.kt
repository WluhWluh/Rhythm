/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreloadWindowPolicyTest {

    @Test
    fun computeWindow_boundsLargeQueueToNextPreloadLimitItems() {
        val queue = List(1_530) { "song-$it" }

        val window = PreloadWindowPolicy.computeWindow(queue, currentIndex = 0, preloadLimit = 3)

        assertEquals(
            linkedMapOf("song-1" to 1, "song-2" to 2, "song-3" to 3),
            window
        )
    }

    @Test
    fun computeWindow_returnsEmptyForUnsetOutOfBoundsOrZeroLimit() {
        val queue = listOf("a", "b", "c")

        assertTrue(PreloadWindowPolicy.computeWindow(queue, C.INDEX_UNSET, 3).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(queue, -1, 3).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(queue, 3, 3).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(queue, 2, 3).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(queue, 0, 0).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(queue, 0, -5).isEmpty())
        assertTrue(PreloadWindowPolicy.computeWindow(emptyList<String>(), 0, 3).isEmpty())
    }

    @Test
    fun computeWindow_clampsExcessivePreloadLimitToHardCap() {
        val queue = List(500) { "song-$it" }

        val window = PreloadWindowPolicy.computeWindow(queue, currentIndex = 10, preloadLimit = 500)

        assertEquals(PreloadController.MAX_PRELOAD_LIMIT, window.size)
        assertEquals(11, window["song-11"])
        assertEquals(10 + PreloadController.MAX_PRELOAD_LIMIT, window["song-${10 + PreloadController.MAX_PRELOAD_LIMIT}"])
    }

    @Test
    fun computeWindow_keepsEarliestIndexForDuplicateItemsInWindow() {
        val queue = listOf("cur", "dup", "other", "dup", "next")

        val window = PreloadWindowPolicy.computeWindow(queue, currentIndex = 0, preloadLimit = 4)

        assertEquals(
            linkedMapOf("dup" to 1, "other" to 2, "next" to 4),
            window
        )
    }

    @Test
    fun diff_keepsUnchangedItemsAtSameIndexAndRemovesMovedOrStaleItems() {
        val current = linkedMapOf("a" to 1, "b" to 2, "c" to 3)
        // Advance current index from 0 to 1, and reorder "c" from index 3 to index 4.
        val desired = linkedMapOf("b" to 2, "d" to 3, "c" to 4)

        val diff = PreloadWindowPolicy.diff(current, desired)

        assertEquals(listOf("a", "c"), diff.toRemove)
        assertEquals(listOf("d" to 3, "c" to 4), diff.toAdd)
    }

    @Test
    fun diff_isEmptyWhenWindowMatches() {
        val current = linkedMapOf("b" to 2, "c" to 3)
        val desired = linkedMapOf("b" to 2, "c" to 3)

        val diff = PreloadWindowPolicy.diff(current, desired)

        assertTrue(diff.toRemove.isEmpty())
        assertTrue(diff.toAdd.isEmpty())
    }
}
