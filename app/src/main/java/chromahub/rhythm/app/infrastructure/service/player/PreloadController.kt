/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.TargetPreloadStatusControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.DataSpec
import chromahub.rhythm.app.features.streaming.di.StreamingMusicModule
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import androidx.core.net.toUri

@OptIn(UnstableApi::class)
class PreloadController(
    private val context: Context,
    private val appSettings: AppSettings
) {
    companion object {
        private const val TAG = "PreloadController"

        /**
         * Hard cap on items registered with [DefaultPreloadManager] at once.
         * Media3 1.11.1's `DefaultPreloadManager` calls `onSkipped` via synchronous `Util.postOrRun`
         * on the main thread for `PRELOAD_STATUS_NOT_PRELOADED` items, so registering a large queue
         * overflows the 8 MB main-thread stack and leaves `ListenerSet.flushEvents()` wedged when
         * caught inside a `MediaSession` future.
         */
        internal const val MAX_PRELOAD_LIMIT = 16
    }

    private var preloadManager: DefaultPreloadManager? = null
    private val targetPreloadStatusControl = PlaylistTargetPreloadStatusControl()
    private var cachedQueue: List<MediaItem> = emptyList()
    private var currentPlayingIndex: Int = C.INDEX_UNSET
    private val trackedItems = LinkedHashMap<MediaItem, Int>()

    init {
        initialize()
    }

    fun initialize() {
        try {
            val limit = currentPreloadLimit()
            targetPreloadStatusControl.preloadLimit = limit

            val mediaSourceFactory = RhythmMediaDataSourceFactory.createMediaSourceFactory(context)

            @Suppress("DEPRECATION")
            val builder = DefaultPreloadManager.Builder(context, targetPreloadStatusControl as TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus>)
                .setMediaSourceFactory(mediaSourceFactory)

            preloadManager = builder.build()
            Log.d(TAG, "PreloadController: DefaultPreloadManager initialized with limit: $limit")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize DefaultPreloadManager, using fallback precaching", e)
        }
    }

    fun setPlayingIndex(index: Int) {
        currentPlayingIndex = index
        syncWindow()
    }

    fun addOrUpdateQueue(
        mediaItems: List<MediaItem>,
        currentIndex: Int = currentPlayingIndex
    ) {
        cachedQueue = mediaItems.toList()
        currentPlayingIndex = currentIndex
        syncWindow()
    }

    fun remove(mediaItem: MediaItem) {
        trackedItems.remove(mediaItem)
        preloadManager?.remove(mediaItem)
    }

    fun getPreloadedMediaSource(mediaItem: MediaItem): androidx.media3.exoplayer.source.MediaSource? {
        return preloadManager?.getMediaSource(mediaItem)
    }

    fun release() {
        trackedItems.clear()
        cachedQueue = emptyList()
        currentPlayingIndex = C.INDEX_UNSET
        targetPreloadStatusControl.currentPlayingIndex = C.INDEX_UNSET
        preloadManager?.release()
        preloadManager = null
    }

    private fun currentPreloadLimit(): Int =
        PreloadWindowPolicy.clampLimit(appSettings.preloadLimit.value)

    private fun syncWindow() {
        val manager = preloadManager ?: return
        val effectiveLimit = currentPreloadLimit()
        val validIndex = if (currentPlayingIndex in cachedQueue.indices) {
            currentPlayingIndex
        } else {
            C.INDEX_UNSET
        }
        val desired = PreloadWindowPolicy.computeWindow(cachedQueue, validIndex, effectiveLimit)
        val diff = PreloadWindowPolicy.diff(trackedItems, desired)

        val previousIndex = targetPreloadStatusControl.currentPlayingIndex
        val previousLimit = targetPreloadStatusControl.preloadLimit
        val hadTrackedItems = trackedItems.isNotEmpty()

        targetPreloadStatusControl.currentPlayingIndex = validIndex
        targetPreloadStatusControl.preloadLimit = effectiveLimit

        try {
            // Update index/limit before removing so if `remove` triggers `maybeAdvanceToNextMediaSourceHolder`
            // for an actively preloading item, stale neighbors outside the new window are not started.
            for (staleItem in diff.toRemove) {
                trackedItems.remove(staleItem)
                manager.remove(staleItem)
            }
            for ((item, rankingIndex) in diff.toAdd) {
                // Only add after removing any prior entry at a different index because
                // BasePreloadManager.add overwrites without releasing the existing holder.
                manager.add(item, rankingIndex)
                trackedItems[item] = rankingIndex
            }
            if (validIndex != C.INDEX_UNSET && validIndex != previousIndex) {
                manager.setCurrentPlayingIndex(validIndex)
            }
            val membershipChanged = diff.toRemove.isNotEmpty() || diff.toAdd.isNotEmpty()
            val windowParamsChanged = validIndex != previousIndex || effectiveLimit != previousLimit
            if ((membershipChanged || windowParamsChanged) && (hadTrackedItems || trackedItems.isNotEmpty())) {
                manager.invalidate()
            }
        } catch (e: Exception) {
            // Guard against escaping Player.Listener callbacks, which would wedge Media3's ListenerSet.
            Log.e(TAG, "Failed to update preload window (index=$validIndex, queueSize=${cachedQueue.size})", e)
        }
    }

    private class PlaylistTargetPreloadStatusControl : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
        var currentPlayingIndex: Int = C.INDEX_UNSET
        var preloadLimit: Int = 3

        override fun getTargetPreloadStatus(rankingData: Int): DefaultPreloadManager.PreloadStatus {
            if (currentPlayingIndex == C.INDEX_UNSET) {
                return DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
            }

            val distance = rankingData - currentPlayingIndex
            return when {
                // Preload the next few songs
                distance in 1..preloadLimit -> {
                    // Stage: source prepared is excellent for warm caching and rapid starts
                    DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_SOURCE_PREPARED
                }
                // Everything else: still return a valid status but at minimum level
                else -> DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
            }
        }
    }
}

internal object PreloadWindowPolicy {

    data class WindowDiff<T>(
        val toRemove: List<T>,
        val toAdd: List<Pair<T, Int>>
    )

    fun clampLimit(limit: Int): Int = limit.coerceIn(0, PreloadController.MAX_PRELOAD_LIMIT)

    /**
     * Selects up to [preloadLimit] upcoming queue entries strictly after [currentIndex],
     * keyed by item with the earliest upcoming queue index retained if duplicates appear.
     */
    fun <T> computeWindow(
        queue: List<T>,
        currentIndex: Int,
        preloadLimit: Int
    ): LinkedHashMap<T, Int> {
        val result = LinkedHashMap<T, Int>()
        val limit = clampLimit(preloadLimit)
        if (limit == 0 || currentIndex !in queue.indices) {
            return result
        }
        val start = currentIndex + 1
        val endExclusive = minOf(queue.size, start + limit)
        for (index in start until endExclusive) {
            val item = queue[index]
            if (!result.containsKey(item)) {
                result[item] = index
            }
        }
        return result
    }

    /**
     * Computes removals and additions needed to move from [current] to [desired].
     * Items whose queue index changed are removed before being re-added so `DefaultPreloadManager`
     * releases the old holder instead of leaking it on overwrite.
     */
    fun <T> diff(
        current: Map<T, Int>,
        desired: Map<T, Int>
    ): WindowDiff<T> {
        val toRemove = ArrayList<T>()
        for ((item, existingIndex) in current) {
            if (desired[item] != existingIndex) {
                toRemove.add(item)
            }
        }
        val toAdd = ArrayList<Pair<T, Int>>()
        for ((item, targetIndex) in desired) {
            if (current[item] != targetIndex) {
                toAdd.add(item to targetIndex)
            }
        }
        return WindowDiff(toRemove = toRemove, toAdd = toAdd)
    }
}
