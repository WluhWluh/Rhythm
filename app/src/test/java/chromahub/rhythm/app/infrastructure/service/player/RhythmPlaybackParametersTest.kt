/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.service.player

import androidx.media3.common.C
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import chromahub.rhythm.app.shared.data.model.TransitionMode
import chromahub.rhythm.app.shared.data.model.TransitionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs

class RhythmPlaybackParametersTest {

    @Test
    fun playbackParameters_clampedCorrectly() {
        val minSpeed = 0.1f.coerceIn(0.25f, 3.0f)
        val maxSpeed = 5.0f.coerceIn(0.25f, 3.0f)
        val normalSpeed = 1.25f.coerceIn(0.25f, 3.0f)

        assertEquals(0.25f, minSpeed, 0.001f)
        assertEquals(3.0f, maxSpeed, 0.001f)
        assertEquals(1.25f, normalSpeed, 0.001f)

        val minPitch = 0.2f.coerceIn(0.5f, 2.0f)
        val maxPitch = 3.0f.coerceIn(0.5f, 2.0f)
        val normalPitch = 0.9f.coerceIn(0.5f, 2.0f)

        assertEquals(0.5f, minPitch, 0.001f)
        assertEquals(2.0f, maxPitch, 0.001f)
        assertEquals(0.9f, normalPitch, 0.001f)
    }

    @Test
    fun floatOutputDecision_inhibitedWhenPlaybackRateModified() {
        fun shouldEnableFloatOutput(
            prefEnabled: Boolean,
            hwSupported: Boolean,
            speed: Float,
            pitch: Float,
            hasEffects: Boolean,
            skipSilence: Boolean
        ): Boolean {
            val isPlaybackRateModified = abs(speed - 1f) > 0.001f || abs(pitch - 1f) > 0.001f
            val hasActiveProcessors = hasEffects || skipSilence || isPlaybackRateModified
            return prefEnabled && hwSupported && !hasActiveProcessors
        }

        // Standard default: float output pref is false -> disabled
        assertFalse(shouldEnableFloatOutput(false, true, 1.0f, 1.0f, false, false))

        // Explicitly enabled by user on supported HW with default speed/pitch -> enabled
        assertTrue(shouldEnableFloatOutput(true, true, 1.0f, 1.0f, false, false))

        // Inhibited when speed is modified (e.g. 1.25x) to allow Sonic time-stretching
        assertFalse(shouldEnableFloatOutput(true, true, 1.25f, 1.0f, false, false))

        // Inhibited when pitch is modified (e.g. 0.9x)
        assertFalse(shouldEnableFloatOutput(true, true, 1.0f, 0.9f, false, false))

        // Inhibited when DSP effects are active
        assertFalse(shouldEnableFloatOutput(true, true, 1.0f, 1.0f, true, false))

        // Inhibited when silence skipping is active
        assertFalse(shouldEnableFloatOutput(true, true, 1.0f, 1.0f, false, true))

        // Inhibited when hardware does not support float output
        assertFalse(shouldEnableFloatOutput(true, false, 1.0f, 1.0f, false, false))
    }

    @Test
    fun sonicAudioProcessor_rejectsHighResIntegerPcmWithoutDownsampling() {
        val sonic = SonicAudioProcessor()
        sonic.setSpeed(1.25f)
        sonic.setPitch(1.0f)

        // 16-bit integer PCM must configure successfully
        val format16Bit = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_16BIT)
        val outputFormat = sonic.configure(format16Bit)
        assertEquals(C.ENCODING_PCM_16BIT, outputFormat.encoding)
        assertTrue(sonic.isActive)

        // 24-bit high-res PCM (standard for high-res FLAC) must be rejected because Sonic does not support 24-bit
        val format24Bit = AudioProcessor.AudioFormat(44100, 2, C.ENCODING_PCM_24BIT)
        try {
            sonic.configure(format24Bit)
            fail("SonicAudioProcessor should reject ENCODING_PCM_24BIT")
        } catch (e: AudioProcessor.UnhandledAudioFormatException) {
            // Expected: confirms that high-res PCM must be converted to 16-bit PCM for Sonic
            assertEquals(C.ENCODING_PCM_24BIT, e.inputAudioFormat.encoding)
        }
    }

    @Test
    fun isPlaybackRateModified_respectsToleranceAndClamping() {
        assertFalse(RhythmPlayerEngine.isPlaybackRateModified(1.0f, 1.0f))
        assertFalse(RhythmPlayerEngine.isPlaybackRateModified(1.0005f, 0.9995f))
        assertTrue(RhythmPlayerEngine.isPlaybackRateModified(1.25f, 1.0f))
        assertTrue(RhythmPlayerEngine.isPlaybackRateModified(1.0f, 0.9f))
        assertTrue(RhythmPlayerEngine.isPlaybackRateModified(0.1f, 1.0f))
        assertTrue(RhythmPlayerEngine.isPlaybackRateModified(1.0f, 3.0f))
    }

    @Test
    fun requiresTempoSync_matchesAutomixWindowAndSkipsManual() {
        assertFalse(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = false, tempoRatio = 1.0f)
            )
        )
        assertFalse(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = false, tempoRatio = 1.001f)
            )
        )
        assertTrue(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = false, tempoRatio = 1.03f)
            )
        )
        assertTrue(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = false, tempoRatio = 0.95f)
            )
        )
        assertFalse(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = false, tempoRatio = 1.08f)
            )
        )
        assertFalse(
            RhythmPlayerEngine.requiresTempoSync(
                TransitionSettings(mode = TransitionMode.OVERLAP, isManualSkip = true, tempoRatio = 1.03f)
            )
        )
    }

    @Test
    fun shouldRebuildForFloatOutputChange_handlesBoundariesWithoutUnnecessaryRebuilds() {
        // Default users (float setting off, standard routing) never rebuild on rate/silence changes.
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = false,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = true
            )
        )
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = false,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = false
            )
        )

        // Unsupported Hi-Fi devices stay 16-bit even when float output is requested.
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = true,
                hiFiSupported = false,
                isBitPerfectRouting = false,
                requires16BitOnly = false
            )
        )

        // Float-enabled Hi-Fi deck rebuilds down to 16-bit when requires16BitOnly turns on,
        // stays steady while it remains on, and rebuilds back to float once it turns off.
        assertTrue(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = true,
                floatSettingEnabled = true,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = true
            )
        )
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = true,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = true
            )
        )
        assertTrue(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = true,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = false
            )
        )
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = true,
                floatSettingEnabled = true,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = false
            )
        )

        // Bit-Perfect routing never triggers a rebuild while active (rate/silence are forced off).
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = false,
                floatSettingEnabled = false,
                hiFiSupported = true,
                isBitPerfectRouting = true,
                requires16BitOnly = false
            )
        )
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = true,
                floatSettingEnabled = true,
                hiFiSupported = true,
                isBitPerfectRouting = true,
                requires16BitOnly = true
            )
        )

        // Leaving Bit-Perfect with floatSettingEnabled=false avoids disrupting 1.0x playback
        // (e.g. seamless Karaoke preemption), but tears down the inherited float sink if
        // 16-bit processing (speed/pitch/skip-silence) is active.
        assertFalse(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = true,
                floatSettingEnabled = false,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = false
            )
        )
        assertTrue(
            RhythmPlayerEngine.shouldRebuildForFloatOutputChange(
                configuredFloatOutput = true,
                floatSettingEnabled = false,
                hiFiSupported = true,
                isBitPerfectRouting = false,
                requires16BitOnly = true
            )
        )
    }
}
