package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * v9 batched diagnostic log.
 *
 * v8 wrote every line with open/write/close (+fsync). The aux 114 poll alone fires at
 * 60-70 Hz, so the logger was the phone-jank hotspot. v9 queues lines in memory and one
 * background thread drains them through a keep-open writer; [VogeDiagLogger.flush] must
 * make everything durable and ordered, and is called by share()/clear().
 */
class VogeDiagLoggerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun flushWritesEveryQueuedLineInOrder() {
        val file = File(tmp.root, "batch.log")
        // Huge interval: nothing is written by the background thread during this test.
        val logger = VogeDiagLogger.forFile(file, flushIntervalMs = 60_000L)
        for (i in 1..200) logger.log("INFO", "PXC_TEST", "line-$i")
        logger.flush()
        val lines = file.readLines().filter { it.isNotBlank() && !it.contains("PXC_LOG_BATCH") }
        assertEquals(200, lines.size)
        lines.forEachIndexed { index, line ->
            assertTrue(line, line.contains(" | INFO | PXC_TEST | line-${index + 1}"))
        }
    }

    @Test
    fun firstLogEmitsTheBatchingMarker() {
        val file = File(tmp.root, "marker.log")
        val logger = VogeDiagLogger.forFile(file, flushIntervalMs = 60_000L)
        logger.log("INFO", "PXC_TEST", "hello")
        logger.flush()
        val text = file.readText()
        assertTrue(text, text.contains("| INFO | PXC_LOG_BATCH |"))
        assertTrue(text, text.contains("mode=async"))
    }

    @Test
    fun flushAppendsAcrossCalls() {
        val file = File(tmp.root, "append.log")
        val logger = VogeDiagLogger.forFile(file, flushIntervalMs = 60_000L)
        logger.log("INFO", "PXC_TEST", "first")
        logger.flush()
        logger.log("WARN", "PXC_TEST", "second")
        logger.flush()
        val lines = file.readLines().filter { it.isNotBlank() && !it.contains("PXC_LOG_BATCH") }
        assertEquals(2, lines.size)
        assertTrue(lines[0], lines[0].contains("| first"))
        assertTrue(lines[1], lines[1].contains("| second"))
    }

    @Test
    fun backgroundThreadFlushesWithoutExplicitFlush() {
        val file = File(tmp.root, "async.log")
        val logger = VogeDiagLogger.forFile(file, flushIntervalMs = 20L)
        logger.log("INFO", "PXC_ASYNC", "one")
        val deadline = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < deadline) {
            if (file.exists() && file.readText().contains("PXC_ASYNC")) break
            Thread.sleep(10)
        }
        assertTrue("background flush must reach the file", file.exists() && file.readText().contains("PXC_ASYNC"))
    }

    @Test
    fun clearFlushesThenTruncatesAndNewLinesSurvive() {
        val file = File(tmp.root, "clear.log")
        val logger = VogeDiagLogger.forFile(file, flushIntervalMs = 60_000L)
        logger.log("INFO", "PXC_TEST", "before-clear")
        logger.flush()
        logger.clear()
        assertEquals("", file.readText())
        logger.log("INFO", "PXC_TEST", "after-clear")
        logger.flush()
        val text = file.readText()
        assertTrue(text, text.contains("after-clear"))
        assertFalse(text, text.contains("before-clear"))
    }

    @Test
    fun recentLinesStayInMemoryForTheUi() {
        val logger = VogeDiagLogger.forFile(File(tmp.root, "recent.log"), flushIntervalMs = 60_000L)
        for (i in 1..5) logger.log("INFO", "PXC_TEST", "r$i")
        val recent = logger.recentLines(3)
        assertEquals(3, recent.size)
        assertTrue(recent[0], recent[0].endsWith("| r5"))
        assertTrue(recent[2], recent[2].endsWith("| r3"))
    }
}
