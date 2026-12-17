/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReporterTest {

    @Test
    fun truncateCrashLog_returnsOriginalWhenWithinLimit() {
        val shortLog = "java.lang.IllegalStateException: boom\n\tat Foo.bar(Foo.kt:1)\n"

        assertSame(shortLog, CrashReporter.truncateCrashLog(shortLog, maxChars = 1_000))
        assertEquals(shortLog, CrashReporter.truncateCrashLog(shortLog, maxChars = shortLog.length))
    }

    @Test
    fun truncateCrashLog_preservesHeadAndTailForDeepStackOverflow() {
        val header = "=== Rhythm App Crash Report ===\njava.lang.StackOverflowError: stack size 8188KB\n"
        val repeatedFrame = "\tat androidx.media3.exoplayer.source.preload.BasePreloadManager.onSkipped(BasePreloadManager.java:428)\n"
        val footer = "\tat androidx.media3.exoplayer.source.preload.BasePreloadManager.lambda\$onCompleted\$1(BasePreloadManager.java:361)\n" +
            "\tat com.android.internal.os.ZygoteInit.main(ZygoteInit.java:929)\n"
        val hugeLog = buildString {
            append(header)
            repeat(10_000) { append(repeatedFrame) }
            append(footer)
        }
        assertTrue(hugeLog.length > 1_000_000)

        val truncated = CrashReporter.truncateCrashLog(hugeLog)

        assertTrue(truncated.length <= CrashReporter.MAX_CRASH_LOG_CHARS)
        assertTrue(truncated.startsWith(header))
        assertTrue(truncated.endsWith(footer))
        assertTrue(truncated.contains("... [truncated "))
    }

    @Test
    fun truncateCrashLog_handlesSingleLineAndTinyLimits() {
        val oneLine = "x".repeat(5_000)

        val truncated = CrashReporter.truncateCrashLog(oneLine, maxChars = 500)
        assertTrue(truncated.length <= 500)
        assertTrue(truncated.contains("... [truncated "))

        assertEquals("", CrashReporter.truncateCrashLog(oneLine, maxChars = 0))
        assertEquals("xxxxxxxxxx", CrashReporter.truncateCrashLog(oneLine, maxChars = 10))
    }
}
