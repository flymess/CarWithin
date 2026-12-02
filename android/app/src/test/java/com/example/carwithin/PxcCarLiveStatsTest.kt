package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PxcCarLiveStatsTest {

    @Test
    fun emitsNothingUntilIntervalElapses() {
        val stats = PxcCarLiveStats(intervalMs = 5000)
        stats.onFrameReceived()
        stats.onFrameDecoded(2_000_000)
        assertNull(stats.line(nowMs = 1000, renderedTotal = 1, width = 800, height = 480, sourceFps = 30))
    }

    @Test
    fun emitsFormattedLineAfterInterval() {
        val stats = PxcCarLiveStats(intervalMs = 5000)
        // first call seeds the window
        assertNull(stats.line(nowMs = 0, renderedTotal = 0, width = 800, height = 480, sourceFps = 30))
        stats.onFrameReceived()
        stats.onFrameReceived()
        stats.onFrameDecoded(3_000_000)
        stats.onFrameDecoded(7_000_000)
        val line = stats.line(nowMs = 5000, renderedTotal = 2, width = 800, height = 480, sourceFps = 30)
        assertNotNull(line)
        assertEquals(
            "PXC_CARLIVE_STATS received=0.4 decoded=0.4 renderedFps=0.4 sourceFps=30 width=800 height=480 decodeMsAvg=5.00",
            line,
        )
    }
}
