/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio.karaoke

import android.content.Context
import chromahub.rhythm.app.core.domain.audio.KaraokeController
import chromahub.rhythm.app.shared.data.model.AppSettings

/**
 * Process-wide holder for the active [KaraokeController], matching Rhythm's `getInstance`
 * singleton convention (`AppSettings`, `ViperSettingsRepository`).
 */
object KaraokeControllerRegistry {
    @Volatile
    private var instance: KaraokeController? = null

    fun get(context: Context): KaraokeController {
        instance?.let { return it }
        return synchronized(this) {
            // Why resolve RhythmKaraokeRuntime directly instead of a stub: Compose screens cache
            // the returned controller via remember(), so returning a placeholder before
            // MediaPlaybackService starts would keep the UI pinned to a non-functional stub.
            instance ?: RhythmKaraokeRuntime.getController(context.applicationContext).also { created ->
                instance = created
                AppSettings.getInstance(context.applicationContext)
                    .setKaraokeForceDisableHandler(created::forceDisableNow)
            }
        }
    }

    /**
     * Replaces the active controller (for example in tests) and binds preemption callbacks into
     * [AppSettings].
     */
    fun install(context: Context, controller: KaraokeController) {
        synchronized(this) {
            instance = controller
            AppSettings.getInstance(context.applicationContext)
                .setKaraokeForceDisableHandler(controller::forceDisableNow)
        }
    }
}
