package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v16 CarLife PCM 声道推断（纯逻辑）。
 *
 * 真机证据：MEDIA 通道 16bit PCM 约 97 KB/s，与 48 kHz 单声道（96 KB/s）吻合；
 * 立体声应为 192 KB/s。阈值取两者中点 rate × 3（48 kHz → 144000 B/s）。
 */
class CarLifeAudioChannelInferenceTest {

    @Test
    fun monoDataRateAt48kIsGuessedMono() {
        val inference = CarLifeAudioChannelInference(windowMs = 3_000)
        assertNull(inference.observe(96_000, nowMs = 0L, sampleRate = 48_000))
        val guess = inference.observe(192_000, nowMs = 3_000L, sampleRate = 48_000)
        assertNotNull(guess)
        assertEquals(1, guess!!.channels)
        assertEquals("mono", guess.name)
        assertEquals(96_000L, guess.bytesPerSec)
        assertEquals(144_000L, guess.threshold)
    }

    @Test
    fun stereoDataRateAt48kIsGuessedStereo() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(inference.observe(192_000, nowMs = 0L, sampleRate = 48_000))
        val guess = inference.observe(0, nowMs = 1_000L, sampleRate = 48_000)
        assertEquals(2, guess!!.channels)
        assertEquals("stereo", guess.name)
        assertEquals(192_000L, guess.bytesPerSec)
    }

    @Test
    fun exactlyAtTheThresholdIsStereo() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(inference.observe(144_000, nowMs = 0L, sampleRate = 48_000))
        val guess = inference.observe(0, nowMs = 1_000L, sampleRate = 48_000)
        assertEquals(2, guess!!.channels)
    }

    @Test
    fun justBelowTheThresholdIsMono() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(inference.observe(143_999, nowMs = 0L, sampleRate = 48_000))
        val guess = inference.observe(0, nowMs = 1_000L, sampleRate = 48_000)
        assertEquals(1, guess!!.channels)
    }

    @Test
    fun noGuessBeforeTheWindowElapses() {
        val inference = CarLifeAudioChannelInference(windowMs = 2_000)
        assertNull(inference.observe(1_000, nowMs = 0L, sampleRate = 48_000))
        assertNull(inference.observe(1_000, nowMs = 1_999L, sampleRate = 48_000))
        assertNotNull(inference.observe(0, nowMs = 2_000L, sampleRate = 48_000))
    }

    @Test
    fun guessIsMadeOnlyOnce() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(inference.observe(96_000, nowMs = 0L, sampleRate = 48_000))
        assertNotNull(inference.observe(0, nowMs = 1_000L, sampleRate = 48_000))
        assertTrue(inference.hasDecided)
        assertNull(inference.observe(960_000, nowMs = 5_000L, sampleRate = 48_000))
    }

    @Test
    fun markDecidedStopsRateInference() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(inference.observe(10_000, nowMs = 0L, sampleRate = 48_000))
        inference.markDecided()
        assertNull(inference.observe(1_000_000, nowMs = 9_000L, sampleRate = 48_000))
        assertTrue(inference.hasDecided)
    }

    @Test
    fun ratePerSecAveragesOverTheObservedWindow() {
        val inference = CarLifeAudioChannelInference(windowMs = 1_000)
        assertEquals(0L, inference.ratePerSec(nowMs = 0L))
        inference.observe(10_000, nowMs = 1_000L, sampleRate = 48_000)
        assertEquals(0L, inference.ratePerSec(nowMs = 1_000L))
        assertEquals(5_000L, inference.ratePerSec(nowMs = 3_000L))
    }

    @Test
    fun otherSampleRatesScaleTheThreshold() {
        assertEquals(48_000L, CarLifeAudioChannelInference.thresholdFor(16_000))
        val mono = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(mono.observe(32_000, nowMs = 0L, sampleRate = 16_000))
        assertEquals(1, mono.observe(0, nowMs = 1_000L, sampleRate = 16_000)!!.channels)

        val stereo = CarLifeAudioChannelInference(windowMs = 1_000)
        assertNull(stereo.observe(64_000, nowMs = 0L, sampleRate = 16_000))
        assertEquals(2, stereo.observe(0, nowMs = 1_000L, sampleRate = 16_000)!!.channels)
    }

    @Test
    fun defaultWindowIsTwoSeconds() {
        assertEquals(2_000L, CarLifeAudioChannelInference.DEFAULT_WINDOW_MS)
    }
}
