package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v8 frame-pump checks.
 *
 * Real-car v7 log: the fps gate dropped early aux 114 polls; the dashboard sent only four
 * polls, then stopped pulling and closed all three ports ~5.3 s after media ready. The
 * T-Box is the media-stream clock, so every poll must be answered. [PxcPumpStats] has no
 * reject path - these tests pin that down plus the PXC_PUMP evidence line.
 */
class PxcPumpStatsTest {

    @Test
    fun everyPollIsAnsweredAndNothingIsDropped() {
        val stats = PxcPumpStats()
        for (t in 0L until 1000L) stats.onServe(frameBytes = 100, repeatedFrame = false, nowMs = t)
        assertEquals("every poll must be answered", 1000L, stats.sent)
        assertEquals(1000L, stats.admittedAll)
        assertEquals("v8 never drops a poll", 0L, stats.droppedRequests)
    }

    @Test
    fun pumpLineIsEmittedEverySixtyAnswers() {
        val stats = PxcPumpStats()
        for (i in 1..180) {
            val line = stats.onServe(frameBytes = 1000, repeatedFrame = false, nowMs = i * 10L)
            if (i % 60 == 0) assertNotNull("line expected at answer #$i", line) else assertNull(line)
        }
        assertEquals(180L, stats.sent)
    }

    @Test
    fun pumpLineReportsEncoderOutputNearThirtyFps() {
        val stats = PxcPumpStats()
        // One second of reality: the encoder emits 30 access units while the dashboard
        // polls 60 times. Each window is 60 answers, so encodedFps must read ~30.
        var line: String? = null
        for (i in 0 until 60) {
            val t = i * 1000L / 60
            if (i % 2 == 0) stats.onEncoded() // 30 encoded frames across the window
            line = stats.onServe(frameBytes = 4000, repeatedFrame = i % 2 == 1, nowMs = t)
        }
        val pump = line!!
        assertTrue(pump, pump.startsWith("PXC_PUMP "))
        assertTrue(pump, pump.contains("sent=#60"))
        assertTrue(pump, pump.contains("admittedAll=60"))
        val fps = Regex("encodedFps=([0-9.]+)").find(pump)!!.groupValues[1].toDouble()
        assertTrue("encodedFps=$fps", fps in 29.0..31.0)
        assertTrue(pump, pump.contains("repeated=30"))
        assertTrue(pump, pump.contains("avgBytes=4000"))
        assertTrue(pump, pump.contains("droppedRequests=0"))
    }

    @Test
    fun encodedCounterTracksAllEncoderOutput() {
        val stats = PxcPumpStats()
        repeat(45) { stats.onEncoded() }
        assertEquals(45L, stats.encoded)
        // Encoder output exists before the first poll: the first PXC_PUMP line still shows it.
        var line: String? = null
        for (i in 0 until 60) {
            line = stats.onServe(frameBytes = 10, repeatedFrame = false, nowMs = (i + 1) * 1000L / 60)
        }
        assertTrue(line!!, line!!.contains("sent=#60"))
        val fps = Regex("encodedFps=([0-9.]+)").find(line!!)!!.groupValues[1].toDouble()
        assertTrue("encodedFps=$fps", fps in 44.0..46.0)
    }
}
