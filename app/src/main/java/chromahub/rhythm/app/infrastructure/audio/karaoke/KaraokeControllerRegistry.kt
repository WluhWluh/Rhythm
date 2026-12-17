/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.audio.karaoke

import android.content.Context
import chromahub.rhythm.app.core.domain.audio.KaraokeController
import chromahub.rhythm.app.core.domain.audio.StubKaraokeController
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
            instance ?: StubKaraokeController().also { created ->
                instance = created
                AppSettings.getInstance(context.applicationContext)
                    .setKaraokeForceDisableHandler(created::forceDisableNow)
            }
        }
    }

    /**
     * Replaces the default placeholder with a real playback-backed controller and binds preemption
     * callbacks into [AppSettings].
     */
    fun install(context: Context, controller: KaraokeController) {
        synchronized(this) {
            instance = controller
            AppSettings.getInstance(context.applicationContext)
                .setKaraokeForceDisableHandler(controller::forceDisableNow)
        }
    }
}
