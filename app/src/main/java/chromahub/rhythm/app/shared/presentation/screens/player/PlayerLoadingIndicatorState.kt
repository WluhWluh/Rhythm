/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * Debounces real media buffering ([isMediaLoading], i.e. Player.STATE_BUFFERING) before exposing
 * it to player loading indicators, and intentionally decouples UI loading state from synthetic
 * `isSeeking` (which holds `true` for a fixed 500ms in MusicViewModel).
 *
 * Fast local seeks and track switches settle before [gracePeriodMs], avoiding intrusive
 * indeterminate loader flashes. Kept as a standalone composable helper to avoid adding
 * extra local state/registers to large player screen composables.
 */
@Composable
internal fun rememberDebouncedMediaLoading(
    isMediaLoading: Boolean,
    gracePeriodMs: Long = 200L
): Boolean {
    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(isMediaLoading, gracePeriodMs) {
        if (isMediaLoading) {
            delay(gracePeriodMs)
            showLoading = true
        } else {
            showLoading = false
        }
    }
    return showLoading
}
