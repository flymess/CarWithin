package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v15 CarLife 音频通道取证：每通道帧数/字节数统计 + 采样打印。
 *
 * 采样规则：每通道前 10 帧逐帧打印，之后每 100 帧打印一行。
 * 取证只打印收到的原始字节，解密后的明文不落日志（只报格式与长度）。
 */
class CarLifeAudioRxTest {

    private fun payload(size: Int): ByteArray = ByteArray(size) { 0x5A }

    @Test
    fun firstTenFramesOfEachChannelAreLogged() {
        val rx = CarLifeAudioRx()
        repeat(10) { index ->
            val line = rx.onPacket("MEDIA", 131073, payload(64), payload(64), false, 1000 + index)
            assertNotNull("frame #${index + 1} must be logged", line)
        }
        assertNull(
            "frame #11 must not be logged",
            rx.onPacket("MEDIA", 131073, payload(64), payload(64), false, 1010),
        )
    }

    @Test
    fun afterTheFirstTenFramesEveryHundredthIsLogged() {
        val rx = CarLifeAudioRx()
        var logged = 0
        repeat(250) { index ->
            val line = rx.onPacket("MEDIA", 131073, payload(8), payload(8), false, index.toLong().toInt())
            if (line != null) logged++
        }
        // 前 10 帧 + 第 100 帧 + 第 200 帧
        assertEquals(12, logged)
    }

    @Test
    fun channelsAreCountedSeparately() {
        val rx = CarLifeAudioRx()
        repeat(3) { rx.onPacket("MEDIA", 1, payload(10), payload(10), false, it) }
        repeat(2) { rx.onPacket("TTS", 2, payload(20), payload(20), false, it) }
        repeat(1) { rx.onPacket("VR", 3, payload(30), payload(30), false, it) }
        assertEquals(6L, rx.totalFrames)
        assertEquals(100L, rx.totalBytes)
        val summary = rx.summary()
        assertTrue(summary, summary.contains("MEDIA:frames=3,bytes=30"))
        assertTrue(summary, summary.contains("TTS:frames=2,bytes=40"))
        assertTrue(summary, summary.contains("VR:frames=1,bytes=30"))
    }

    @Test
    fun sampledLineCarriesTheForensicFields() {
        val rx = CarLifeAudioRx()
        val first = rx.onPacket(
            "MEDIA",
            131073,
            byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x00),
            byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x00),
            false,
            500,
        )
        assertNotNull(first)
        val line = first!!
        assertTrue(line, line.contains("channel=MEDIA"))
        assertTrue(line, line.contains("msg=131073"))
        assertTrue(line, line.contains("len=3"))
        assertTrue(line, line.contains("decLen=3"))
        assertTrue(line, line.contains("dec=0"))
        assertTrue(line, line.contains("fmt=ADTS"))
        assertTrue(line, line.contains("hex=fff100"))
        assertTrue(line, line.contains("ts=500"))
        assertTrue(line, line.contains("dt=-1"))

        val second = rx.onPacket(
            "MEDIA",
            131073,
            byteArrayOf(0x01, 0x02, 0x03),
            byteArrayOf(0x01, 0x02, 0x03),
            false,
            540,
        )
        assertNotNull(second)
        assertTrue(second!!, second.contains("dt=40"))
    }

    @Test
    fun decryptedLengthIsRecordedNextToTheRawLength() {
        val rx = CarLifeAudioRx()
        val line = rx.onPacket("TTS", 9, payload(4), payload(16), true, 1)
        assertNotNull(line)
        assertTrue(line!!, line.contains("len=16"))
        assertTrue(line, line.contains("decLen=4"))
        assertTrue(line, line.contains("dec=1"))
    }

    @Test
    fun theDecryptedPlaintextIsNeverPrinted() {
        val rx = CarLifeAudioRx()
        val raw = ByteArray(16) { 0x00 }
        val plain = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(), 0x01)
        val line = rx.onPacket("MEDIA", 131073, plain, raw, true, 7)
        assertNotNull(line)
        // hex 只打印收到的原始字节（这里是 16 个 0x00），解密后的内容一个字都不出现。
        assertTrue(line!!, line.contains("hex=" + "00".repeat(16)))
        assertFalse(line, line.contains("abcdef"))
    }

    @Test
    fun pcmFramesAreReportedAsPcm() {
        val rx = CarLifeAudioRx()
        val line = rx.onPacket("VR", 5, byteArrayOf(0x11, 0x22), byteArrayOf(0x11, 0x22), false, 3)
        assertNotNull(line)
        assertTrue(line!!, line.contains("fmt=PCM"))
    }

    @Test
    fun noFramesMeansNoSummary() {
        val rx = CarLifeAudioRx()
        assertEquals(0L, rx.totalFrames)
        assertEquals("none", rx.summary())
    }
}
