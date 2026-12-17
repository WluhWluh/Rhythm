/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.audio

import chromahub.rhythm.app.core.domain.audio.AUDIO_ROUTING_BIT_PERFECT
import chromahub.rhythm.app.core.domain.audio.AUDIO_ROUTING_DEFAULT
import chromahub.rhythm.app.core.domain.audio.AUDIO_ROUTING_SYSTEM
import chromahub.rhythm.app.core.domain.audio.BATTERY_SAVER_AUTO
import chromahub.rhythm.app.core.domain.audio.BATTERY_SAVER_MANUAL
import chromahub.rhythm.app.core.domain.audio.KaraokeBannerEvent
import chromahub.rhythm.app.core.domain.audio.KaraokeExclusivityInput
import chromahub.rhythm.app.core.domain.audio.KaraokeExclusivityPolicy
import chromahub.rhythm.app.core.domain.audio.KaraokeLocalModelState
import chromahub.rhythm.app.core.domain.audio.KaraokeMixCurve
import chromahub.rhythm.app.core.domain.audio.KaraokePreemptDecision
import chromahub.rhythm.app.core.domain.audio.KaraokePreemptReason
import chromahub.rhythm.app.core.domain.audio.StubKaraokeController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaraokeExclusivityPolicyTest {

    private fun KaraokeExclusivityInput.apply(decision: KaraokePreemptDecision): KaraokeExclusivityInput = copy(
        rawAudioRoutingMode = decision.nextRawAudioRoutingMode ?: rawAudioRoutingMode,
        rawAudioOffloadEnabled = decision.nextRawAudioOffloadEnabled ?: rawAudioOffloadEnabled,
        batterySaverEnabled = decision.nextBatterySaverEnabled ?: batterySaverEnabled,
        batterySaverMode = decision.nextBatterySaverMode ?: batterySaverMode,
        batterySaverEnableOffload = decision.nextBatterySaverEnableOffload ?: batterySaverEnableOffload,
        isKaraokeEnabled = if (decision.shouldForceDisableKaraoke) false else isKaraokeEnabled,
        isKaraokeSessionHoldingAudio = if (decision.shouldForceDisableKaraoke) false else isKaraokeSessionHoldingAudio
    )

    @Test
    fun `enabling karaoke suppresses bit-perfect and offload without mutating raw lite mode lock`() {
        val base = KaraokeExclusivityInput(
            rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
            rawAudioOffloadEnabled = true,
            batterySaverEnabled = true,
            batterySaverMode = BATTERY_SAVER_AUTO,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = false // simulates no AudioSink bound yet
        )

        val state = KaraokeExclusivityPolicy.evaluate(base)

        assertEquals(AUDIO_ROUTING_DEFAULT, state.effectiveAudioRoutingMode)
        assertFalse(state.isBitPerfectEffective)
        assertTrue(state.isBitPerfectSuppressedByKaraoke)
        assertFalse(state.isAudioOffloadActive)
        assertFalse(state.isOffloadEnforcedEffective)
        assertTrue(state.isAudioOffloadSuppressedByKaraoke)
        assertFalse(state.isBatterySaverEnableOffloadEffective)
        // Raw Lite Mode lock stays true so unrelated DSP UI switches stay grayed out.
        assertTrue(state.isOffloadEnforcedByLiteMode)
    }

    @Test
    fun `enable banner reflects suppressed features and stays silent during grace re-enable and expiry`() {
        val initial = KaraokeExclusivityInput(rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT)
        val enabled = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = initial,
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedBitPerfect, enabled.banner)
        assertTrue(enabled.holdingAudio)

        // Manual disable enters grace window: enabled=false, holdingAudio=true -> silent, still suppressed.
        val afterEnable = initial.copy(isKaraokeEnabled = true, isKaraokeSessionHoldingAudio = true)
        val grace = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = afterEnable,
            nextEnabled = false,
            nextHoldingAudio = true
        )
        assertNull(grace.banner)
        assertFalse(grace.enabled)
        assertTrue(grace.holdingAudio)

        val graceInput = initial.copy(isKaraokeEnabled = false, isKaraokeSessionHoldingAudio = true)
        assertFalse(KaraokeExclusivityPolicy.evaluate(graceInput).isBitPerfectEffective)

        // Re-enabling inside the grace window does not re-emit a pause banner.
        val reEnabled = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = graceInput,
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertNull(reEnabled.banner)

        // Grace window expires: silent, and Bit-Perfect automatically restores from raw preference.
        val released = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = graceInput,
            nextEnabled = false,
            nextHoldingAudio = false
        )
        assertNull(released.banner)
        assertFalse(released.holdingAudio)
        val restored = KaraokeExclusivityPolicy.evaluate(
            initial.copy(isKaraokeEnabled = false, isKaraokeSessionHoldingAudio = false)
        )
        assertTrue(restored.isBitPerfectEffective)
    }

    @Test
    fun `enable banner follows effective precedence and distinguishes lite mode offload`() {
        val offloadOnly = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(rawAudioOffloadEnabled = true),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedAudioOffload, offloadOnly.banner)

        val liteAutoOffloadOnly = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(batterySaverEnabled = true, batterySaverMode = BATTERY_SAVER_AUTO),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedLiteModeOffload, liteAutoOffloadOnly.banner)

        val liteManualOffloadOnly = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(
                batterySaverEnabled = true,
                batterySaverMode = BATTERY_SAVER_MANUAL,
                batterySaverEnableOffload = true
            ),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedLiteModeOffload, liteManualOffloadOnly.banner)

        val liteManualWithoutOffload = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(
                batterySaverEnabled = true,
                batterySaverMode = BATTERY_SAVER_MANUAL,
                batterySaverEnableOffload = false
            ),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertNull(liteManualWithoutOffload.banner)

        // Lite Mode takes precedence over the standalone offload toggle ("Always enabled in Lite Mode").
        val liteAndRawOffload = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(
                rawAudioOffloadEnabled = true,
                batterySaverEnabled = true,
                batterySaverMode = BATTERY_SAVER_AUTO
            ),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedLiteModeOffload, liteAndRawOffload.banner)

        // Bit-Perfect shadows both standalone offload and Lite Mode offload in Rhythm's player/UI,
        // so the banner reports only Bit-Perfect while evaluate() still suppresses all raw flags.
        val bitPerfectAndRawOffloadInput = KaraokeExclusivityInput(
            rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
            rawAudioOffloadEnabled = true
        )
        assertEquals(
            KaraokeBannerEvent.PausedBitPerfect,
            KaraokeExclusivityPolicy.onKaraokeStateChanged(
                current = bitPerfectAndRawOffloadInput,
                nextEnabled = true,
                nextHoldingAudio = true
            ).banner
        )
        val suppressedBoth = KaraokeExclusivityPolicy.evaluate(
            bitPerfectAndRawOffloadInput.copy(isKaraokeEnabled = true, isKaraokeSessionHoldingAudio = true)
        )
        assertFalse(suppressedBoth.isBitPerfectEffective)
        assertFalse(suppressedBoth.isAudioOffloadActive)

        val bitPerfectAndLiteOffload = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(
                rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
                batterySaverEnabled = true,
                batterySaverMode = BATTERY_SAVER_AUTO
            ),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertEquals(KaraokeBannerEvent.PausedBitPerfect, bitPerfectAndLiteOffload.banner)

        val neither = KaraokeExclusivityPolicy.onKaraokeStateChanged(
            current = KaraokeExclusivityInput(),
            nextEnabled = true,
            nextHoldingAudio = true
        )
        assertNull(neither.banner)

        assertEquals(
            KaraokeBannerEvent.PausedLiteModeOffload,
            KaraokeExclusivityPolicy.resolvePausedBanner(
                rawAudioRoutingMode = AUDIO_ROUTING_DEFAULT,
                rawAudioOffloadEnabled = false,
                isOffloadEnforcedByLiteMode = true
            )
        )
        assertEquals(
            KaraokeBannerEvent.PausedBitPerfect,
            KaraokeExclusivityPolicy.resolvePausedBanner(
                rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
                rawAudioOffloadEnabled = true,
                isOffloadEnforcedByLiteMode = true
            )
        )
    }

    @Test
    fun `preempting via bit-perfect notifies when active and stays silent during grace`() {
        val active = KaraokeExclusivityInput(
            rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )
        val activeDecision = KaraokeExclusivityPolicy.requestAudioRoutingMode(active, AUDIO_ROUTING_BIT_PERFECT)
        assertEquals(KaraokePreemptReason.BIT_PERFECT, activeDecision.preemptReason)
        assertEquals(KaraokeBannerEvent.PreemptedByBitPerfect, activeDecision.banner)
        assertTrue(KaraokeExclusivityPolicy.evaluate(active.apply(activeDecision)).isBitPerfectEffective)

        val grace = active.copy(isKaraokeEnabled = false, isKaraokeSessionHoldingAudio = true)
        val graceDecision = KaraokeExclusivityPolicy.requestAudioRoutingMode(grace, AUDIO_ROUTING_BIT_PERFECT)
        assertEquals(KaraokePreemptReason.BIT_PERFECT, graceDecision.preemptReason)
        assertNull(graceDecision.banner)
        assertTrue(KaraokeExclusivityPolicy.evaluate(grace.apply(graceDecision)).isBitPerfectEffective)
    }

    @Test
    fun `switching routing to standard or system during karaoke keeps karaoke running and skips later restore`() {
        val active = KaraokeExclusivityInput(
            rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )
        val toSystem = KaraokeExclusivityPolicy.requestAudioRoutingMode(active, AUDIO_ROUTING_SYSTEM)
        assertFalse(toSystem.shouldForceDisableKaraoke)
        assertNull(toSystem.banner)

        val updated = active.apply(toSystem)
        assertTrue(updated.isKaraokeEnabled)
        assertEquals(AUDIO_ROUTING_SYSTEM, updated.rawAudioRoutingMode)

        val afterRelease = KaraokeExclusivityPolicy.evaluate(
            updated.copy(isKaraokeEnabled = false, isKaraokeSessionHoldingAudio = false)
        )
        assertFalse(afterRelease.isBitPerfectEffective)
        assertEquals(AUDIO_ROUTING_SYSTEM, afterRelease.effectiveAudioRoutingMode)
    }

    @Test
    fun `requesting offload when only lite mode forced offload does not pollute raw offload pref`() {
        val active = KaraokeExclusivityInput(
            rawAudioOffloadEnabled = false,
            batterySaverEnabled = true,
            batterySaverMode = BATTERY_SAVER_AUTO,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )
        val decision = KaraokeExclusivityPolicy.requestAudioOffloadEnabled(active, true)
        assertEquals(KaraokePreemptReason.LITE_MODE_OFFLOAD, decision.preemptReason)
        assertEquals(KaraokeBannerEvent.PreemptedByLiteModeOffload, decision.banner)
        assertNull(decision.nextRawAudioOffloadEnabled)

        val updated = active.apply(decision)
        assertFalse(updated.rawAudioOffloadEnabled)
        assertTrue(KaraokeExclusivityPolicy.evaluate(updated).isAudioOffloadActive)
    }

    @Test
    fun `requesting lite mode transitions preempts only when offload is newly enforced or restored`() {
        // Enabling Lite Mode in manual mode with offload=false must not stop Karaoke.
        val manualOff = KaraokeExclusivityInput(
            batterySaverEnabled = false,
            batterySaverMode = BATTERY_SAVER_MANUAL,
            batterySaverEnableOffload = false,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )
        val enableManualOff = KaraokeExclusivityPolicy.requestBatterySaverEnabled(manualOff, true)
        assertFalse(enableManualOff.shouldForceDisableKaraoke)

        // Enabling manual offload while Lite Mode is OFF (e.g. from Settings Search) must not stop Karaoke.
        val searchToggleWhileOff = KaraokeExclusivityPolicy.requestBatterySaverEnableOffload(manualOff, true)
        assertFalse(searchToggleWhileOff.shouldForceDisableKaraoke)

        // Switching manual -> auto while Lite Mode is ON preempts Karaoke.
        val manualOn = manualOff.copy(batterySaverEnabled = true)
        val toAuto = KaraokeExclusivityPolicy.requestBatterySaverMode(manualOn, BATTERY_SAVER_AUTO)
        assertEquals(KaraokePreemptReason.LITE_MODE_OFFLOAD, toAuto.preemptReason)
        assertEquals(KaraokeBannerEvent.PreemptedByLiteModeOffload, toAuto.banner)

        // Switching auto -> manual does not preempt Karaoke.
        val autoOn = manualOn.copy(batterySaverMode = BATTERY_SAVER_AUTO, batterySaverEnableOffload = true)
        val toManual = KaraokeExclusivityPolicy.requestBatterySaverMode(autoOn, BATTERY_SAVER_MANUAL)
        assertFalse(toManual.shouldForceDisableKaraoke)

        // Explicitly tapping the paused Auto offload row restores Lite Mode offload and preempts Karaoke.
        val restore = KaraokeExclusivityPolicy.requestRestoreLiteModeOffload(autoOn)
        assertEquals(KaraokePreemptReason.LITE_MODE_OFFLOAD, restore.preemptReason)
        assertEquals(KaraokeBannerEvent.PreemptedByLiteModeOffload, restore.banner)

        // Same restore during grace is silent.
        val restoreGrace = KaraokeExclusivityPolicy.requestRestoreLiteModeOffload(
            autoOn.copy(isKaraokeEnabled = false, isKaraokeSessionHoldingAudio = true)
        )
        assertEquals(KaraokePreemptReason.LITE_MODE_OFFLOAD, restoreGrace.preemptReason)
        assertNull(restoreGrace.banner)
    }

    @Test
    fun `enabling manual offload while lite mode is on preempts karaoke`() {
        val active = KaraokeExclusivityInput(
            batterySaverEnabled = true,
            batterySaverMode = BATTERY_SAVER_MANUAL,
            batterySaverEnableOffload = false,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )
        val decision = KaraokeExclusivityPolicy.requestBatterySaverEnableOffload(active, true)
        assertEquals(KaraokePreemptReason.LITE_MODE_OFFLOAD, decision.preemptReason)
        assertEquals(true, decision.nextBatterySaverEnableOffload)
    }

    @Test
    fun `shadowed offload actions do not preempt karaoke while bit-perfect is selected`() {
        val active = KaraokeExclusivityInput(
            rawAudioRoutingMode = AUDIO_ROUTING_BIT_PERFECT,
            rawAudioOffloadEnabled = true,
            batterySaverEnabled = true,
            batterySaverMode = BATTERY_SAVER_AUTO,
            batterySaverEnableOffload = false,
            isKaraokeEnabled = true,
            isKaraokeSessionHoldingAudio = true
        )

        val offloadOn = KaraokeExclusivityPolicy.requestAudioOffloadEnabled(active, true)
        assertFalse(offloadOn.shouldForceDisableKaraoke)
        assertNull(offloadOn.banner)
        assertNull(offloadOn.nextRawAudioOffloadEnabled)

        val offloadOff = KaraokeExclusivityPolicy.requestAudioOffloadEnabled(active, false)
        assertFalse(offloadOff.shouldForceDisableKaraoke)
        assertNull(offloadOff.banner)
        assertNull(offloadOff.nextRawAudioOffloadEnabled)

        val restoreLite = KaraokeExclusivityPolicy.requestRestoreLiteModeOffload(active)
        assertFalse(restoreLite.shouldForceDisableKaraoke)
        assertNull(restoreLite.banner)

        val manualBase = active.copy(batterySaverEnabled = false, batterySaverMode = BATTERY_SAVER_MANUAL)
        val enableLite = KaraokeExclusivityPolicy.requestBatterySaverEnabled(
            manualBase.copy(batterySaverMode = BATTERY_SAVER_AUTO),
            true
        )
        assertFalse(enableLite.shouldForceDisableKaraoke)
        assertEquals(true, enableLite.nextBatterySaverEnabled)
        assertFalse(KaraokeExclusivityPolicy.evaluate(manualBase.apply(enableLite)).isAudioOffloadActive)

        val toAuto = KaraokeExclusivityPolicy.requestBatterySaverMode(
            manualBase.copy(batterySaverEnabled = true),
            BATTERY_SAVER_AUTO
        )
        assertFalse(toAuto.shouldForceDisableKaraoke)
        assertEquals(BATTERY_SAVER_AUTO, toAuto.nextBatterySaverMode)

        val manualOffload = KaraokeExclusivityPolicy.requestBatterySaverEnableOffload(
            manualBase.copy(batterySaverEnabled = true),
            true
        )
        assertFalse(manualOffload.shouldForceDisableKaraoke)
        assertEquals(true, manualOffload.nextBatterySaverEnableOffload)
        assertFalse(KaraokeExclusivityPolicy.evaluate(manualBase.copy(batterySaverEnabled = true).apply(manualOffload)).isAudioOffloadActive)

        // Explicitly re-selecting Bit-Perfect itself still preempts Karaoke as expected.
        val bitPerfect = KaraokeExclusivityPolicy.requestAudioRoutingMode(active, AUDIO_ROUTING_BIT_PERFECT)
        assertEquals(KaraokePreemptReason.BIT_PERFECT, bitPerfect.preemptReason)
        assertEquals(KaraokeBannerEvent.PreemptedByBitPerfect, bitPerfect.banner)
    }

    @Test
    fun `mix curve and stub controller defaults match contract`() {
        assertEquals(KaraokeMixCurve.DEFAULT_BLEND, KaraokeMixCurve.sanitizeBlend(Float.NaN), 0f)
        assertEquals(0f, KaraokeMixCurve.sanitizeBlend(-2f), 0f)
        assertEquals(1f, KaraokeMixCurve.sanitizeBlend(3f), 0f)

        val center = KaraokeMixCurve.gainsForBlend(0.5f)
        assertEquals(1f, center.vocalGain, 1e-6f)
        assertEquals(1f, center.accompGain, 1e-6f)

        val vocalsOnly = KaraokeMixCurve.gainsForBlend(0f)
        assertEquals(1f, vocalsOnly.vocalGain, 1e-6f)
        assertEquals(0f, vocalsOnly.accompGain, 1e-6f)

        val accompOnly = KaraokeMixCurve.gainsForBlend(1f)
        assertEquals(0f, accompOnly.vocalGain, 1e-6f)
        assertEquals(1f, accompOnly.accompGain, 1e-6f)

        val stub = StubKaraokeController()
        assertEquals(KaraokeLocalModelState.Missing, stub.state.value.localModelState)
        assertFalse(stub.state.value.isModelReady)
        stub.setEnabled(true)
        assertFalse(stub.state.value.enabled)
        stub.previewBlend(0.25f)
        assertEquals(0.25f, stub.state.value.liveBlend, 1e-6f)
        assertEquals(0.5f, stub.state.value.savedBlend, 1e-6f)
        stub.commitBlend(0.25f)
        assertEquals(0.25f, stub.state.value.savedBlend, 1e-6f)
        stub.resetBlend()
        assertEquals(0.5f, stub.state.value.savedBlend, 1e-6f)
        stub.forceDisableNow()
        assertFalse(stub.state.value.enabled)
    }
}
