/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaybackDiagnosticsLogTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun breadcrumbBuffer_evictsOldestBeyondCapacityInChronologicalOrder() {
        val buffer = PlaybackBreadcrumbBuffer(capacity = 3)
        for (i in 1..5) {
            buffer.record("event-$i", nowMs = 1_700_000_000_000L + i * 100L)
        }

        val snapshot = buffer.snapshot()
        assertEquals(3, snapshot.size)
        assertTrue(snapshot[0].endsWith(" event-3"))
        assertTrue(snapshot[1].endsWith(" event-4"))
        assertTrue(snapshot[2].endsWith(" event-5"))
    }

    @Test
    fun breadcrumbBuffer_recordIfChangedSuppressesIdenticalValuesPerKey() {
        val buffer = PlaybackBreadcrumbBuffer(capacity = 8)

        assertTrue(buffer.recordIfChanged("karaoke", "on|RUNNING_WET", "karaoke on", 1_000L))
        assertFalse(buffer.recordIfChanged("karaoke", "on|RUNNING_WET", "karaoke on", 2_000L))
        assertTrue(buffer.recordIfChanged("offload", "false", "offload false", 2_500L))
        assertTrue(buffer.recordIfChanged("karaoke", "off|GRACE_UNITY", "karaoke grace", 3_000L))

        val snapshot = buffer.snapshot()
        assertEquals(3, snapshot.size)
        assertTrue(snapshot[0].endsWith(" karaoke on"))
        assertTrue(snapshot[1].endsWith(" offload false"))
        assertTrue(snapshot[2].endsWith(" karaoke grace"))
    }

    @Test
    fun duplicateReportGate_suppressesSameSignatureInsideWindowAndReportsCountAfterward() {
        val gate = DuplicateReportGate(windowMs = 5_000L)

        assertEquals(0, gate.checkAndRecord("sigA", 10_000L))
        assertEquals(-1, gate.checkAndRecord("sigA", 12_000L))
        assertEquals(-1, gate.checkAndRecord("sigA", 14_999L))
        assertEquals(2, gate.checkAndRecord("sigA", 15_000L))
        assertEquals(0, gate.checkAndRecord("sigB", 15_500L))
        assertEquals(0, gate.checkAndRecord("sigA", 16_000L))
    }

    @Test
    fun formatReport_preservesContextAndRootCauseWhenStackTraceIsHuge() {
        val hugeStack = buildString {
            appendLine("androidx.media3.exoplayer.ExoPlaybackException: Unexpected runtime error")
            repeat(800) { appendLine("\tat com.example.Noise.frame(Noise.kt:$it)") }
            appendLine("Caused by: java.lang.IllegalStateException: sentinel root cause")
            appendLine("\tat io.github.wluhwluh.separation.Test.boom(Test.kt:42)")
        }
        val payload = PlaybackDiagnosticsLog.ReportPayload(
            headerLine = "=== Playback Error: ERROR_CODE_UNSPECIFIED — 小王日记 ===",
            timestampMs = 1_797_500_549_829L,
            appLine = "5.7.521.1434 (575211434) | pid=5598 | debug=true",
            deviceLine = "samsung SM-S9310 | Android 15 (API 35)",
            outcome = "reported",
            summaryLines = listOf(
                "Track" to "mediaId=1488 | title=小王日记",
                "Karaoke" to "enabled=true | phase=RUNNING_WET"
            ),
            recentEvents = listOf("17:42:28.000 seek 1000->295000", "17:42:29.829 error 1000"),
            stackTrace = hugeStack
        )

        val formatted = PlaybackDiagnosticsLog.formatReport(payload)

        assertTrue(formatted.length <= PlaybackDiagnosticsLog.MAX_REPORT_CHARS)
        assertTrue(formatted.startsWith("=== Playback Error: ERROR_CODE_UNSPECIFIED — 小王日记 ==="))
        assertTrue(formatted.contains("Karaoke: enabled=true | phase=RUNNING_WET"))
        assertTrue(formatted.contains("--- Recent Playback Events (2/${PlaybackDiagnosticsLog.MAX_BREADCRUMBS}) ---"))
        assertTrue(formatted.contains("17:42:28.000 seek 1000->295000"))
        assertTrue(formatted.contains("sentinel root cause"))
    }

    @Test
    fun sanitizeInline_stripsNewlinesAndClampsLength() {
        assertEquals("null", PlaybackDiagnosticsLog.sanitizeInline(null))
        assertEquals("\"\"", PlaybackDiagnosticsLog.sanitizeInline("  \r\n  "))
        assertEquals("line1  line2", PlaybackDiagnosticsLog.sanitizeInline("line1\r\nline2"))
        assertEquals("abcd…", PlaybackDiagnosticsLog.sanitizeInline("abcdefg", maxLen = 5))
    }

    @Test
    fun appendWithRotation_rotatesAtLimitAndClearRemovesBothFiles() {
        val dir = tempFolder.newFolder("diag")
        val first = "A".repeat(80)
        val second = "B".repeat(80)
        val third = "C".repeat(80)

        PlaybackDiagnosticsLog.appendWithRotation(dir, first, maxFileBytes = 120L)
        PlaybackDiagnosticsLog.appendWithRotation(dir, second, maxFileBytes = 120L)
        PlaybackDiagnosticsLog.appendWithRotation(dir, third, maxFileBytes = 120L)

        val active = File(dir, "playback_errors.log")
        val backup = File(dir, "playback_errors.log.1")
        assertTrue(active.exists())
        assertTrue(backup.exists())
        assertEquals("$third\n\n", active.readText())
        assertEquals("$second\n\n", backup.readText())

        PlaybackDiagnosticsLog.clearLogFiles(dir)
        assertFalse(active.exists())
        assertFalse(backup.exists())
    }
}
