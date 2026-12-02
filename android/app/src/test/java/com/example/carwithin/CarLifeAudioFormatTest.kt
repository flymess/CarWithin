package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v15 CarLife 音频格式识别与播放路由。
 *
 * 覆盖三件事：
 *  - ADTS 帧头识别（0xFF 且 (b1 & 0xF6) == 0xF0）；
 *  - PCM / AAC 分支选择；
 *  - 开关关闭时一帧都不播。
 */
class CarLifeAudioFormatTest {

    /** 48 kHz / 立体声 / AAC-LC 的 ADTS 头（帧长 10，后接 3 个负载字节）。 */
    private fun adts48kStereo(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte(), 0x01, 0x40, 0x1F, 0x11, 0x22, 0x33,
    )

    @Test
    fun adtsHeaderIsRecognised() {
        assertTrue(CarLifeAudioFormat.isAdts(adts48kStereo()))
    }

    @Test
    fun nonAdtsFramesAreRejected() {
        // 首字节不是 0xFF
        assertFalse(CarLifeAudioFormat.isAdts(byteArrayOf(0xFE.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte())))
        // layer 位不为 0（b1 = 0xF3 → 0xF3 & 0xF6 = 0xF2）
        assertFalse(CarLifeAudioFormat.isAdts(byteArrayOf(0xFF.toByte(), 0xF3.toByte(), 0x4C, 0x80.toByte())))
        // 太短
        assertFalse(CarLifeAudioFormat.isAdts(byteArrayOf(0xFF.toByte())))
        assertFalse(CarLifeAudioFormat.isAdts(byteArrayOf()))
    }

    @Test
    fun mpeg2AdtsIsStillAdts() {
        // bit3 是 MPEG 版本位，不参与判定：0xF9 & 0xF6 = 0xF0
        assertTrue(CarLifeAudioFormat.isAdts(byteArrayOf(0xFF.toByte(), 0xF9.toByte(), 0x4C, 0x80.toByte())))
    }

    @Test
    fun adtsInfoReadsSampleRateAndChannels() {
        val info = CarLifeAudioFormat.adtsInfo(adts48kStereo())
        assertEquals(3, info?.sampleRateIndex)
        assertEquals(48000, info?.sampleRate)
        assertEquals(2, info?.channelConfig)
        assertEquals(2, info?.channels)
        assertEquals(7, info?.headerLength)
        assertEquals(10, info?.frameLength)
    }

    @Test
    fun adtsPayloadStripsTheHeader() {
        val payload = CarLifeAudioFormat.adtsPayload(adts48kStereo())
        assertEquals(3, payload?.size)
        assertEquals("112233", CarLifeAudioFormat.hexPreview(payload!!))
    }

    @Test
    fun adtsPayloadIsNullWhenThereIsNoAdtsHeader() {
        assertNull(CarLifeAudioFormat.adtsPayload(byteArrayOf(0x01, 0x02, 0x03)))
        assertNull(CarLifeAudioFormat.adtsPayload(ByteArray(0)))
    }

    @Test
    fun audioSpecificConfigEncodesAacLc48kStereo() {
        val info = CarLifeAudioFormat.adtsInfo(adts48kStereo())
        val asc = CarLifeAudioFormat.audioSpecificConfig(info!!)!!
        assertEquals(2, asc.size)
        // AAC-LC(2) / 采样率索引 3(48 kHz) / 声道配置 2
        assertEquals("1190", CarLifeAudioFormat.hexPreview(asc))
    }

    @Test
    fun routerStripsTheAdtsHeaderForTheDecoder() {
        val router = CarLifeAudioRouter(enabled = true)
        val route = router.route(adts48kStereo()) as CarLifeAudioRouter.Route.Aac
        assertEquals(1, route.data.size)
        assertEquals("112233", CarLifeAudioFormat.hexPreview(route.data[0]))
        assertEquals(48000, route.info?.sampleRate)
        assertEquals(2, route.info?.channels)
    }

    @Test
    fun adtsSplitWalksSeveralFramesInOnePacket() {
        val two = adts48kStereo() + adts48kStereo()
        val units = CarLifeAudioFormat.adtsSplit(two)
        assertEquals(2, units.size)
        assertEquals("112233", CarLifeAudioFormat.hexPreview(units[0]))
        assertEquals("112233", CarLifeAudioFormat.hexPreview(units[1]))
    }

    @Test
    fun adtsSplitKeepsTheWholePayloadWhenTheHeaderIsBroken() {
        // 帧长字段写错（比实际长度短）→ 只能按"一整包都是负载"处理
        val broken = byteArrayOf(
            0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte(), 0x00, 0x00, 0x1F, 0x11, 0x22, 0x33,
        )
        val units = CarLifeAudioFormat.adtsSplit(broken)
        assertEquals(1, units.size)
        assertEquals("112233", CarLifeAudioFormat.hexPreview(units[0]))
    }

    @Test
    fun adtsInfoIsNullForPlainPcm() {
        assertNull(CarLifeAudioFormat.adtsInfo(byteArrayOf(0x01, 0x02, 0x03, 0x04)))
    }

    @Test
    fun modeFollowsTheFrameHeader() {
        assertEquals(CarLifeAudioFormat.Mode.AAC_ADTS, CarLifeAudioFormat.detectMode(adts48kStereo()))
        assertEquals(CarLifeAudioFormat.Mode.PCM_S16LE, CarLifeAudioFormat.detectMode(byteArrayOf(0x11, 0x22, 0x33)))
    }

    @Test
    fun routerPicksTheAacPathForAdtsAndPcmPathOtherwise() {
        val router = CarLifeAudioRouter(enabled = true)
        val adts = router.route(adts48kStereo())
        assertTrue(adts is CarLifeAudioRouter.Route.Aac)
        assertEquals(CarLifeAudioFormat.Mode.AAC_ADTS, router.mode)

        val pcm = router.route(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        assertTrue(pcm is CarLifeAudioRouter.Route.Pcm)
        assertEquals(CarLifeAudioFormat.Mode.PCM_S16LE, router.mode)
        assertEquals(2L, router.frames)
    }

    @Test
    fun routerDropsEverythingWhenLocalPlaybackIsOff() {
        val router = CarLifeAudioRouter(enabled = false)
        assertNull(router.route(adts48kStereo()))
        assertNull(router.route(byteArrayOf(0x11, 0x22)))
        assertEquals(0L, router.frames)
        assertNull(router.mode)
    }

    @Test
    fun pcmRouteDropsTheOddTrailingByte() {
        val router = CarLifeAudioRouter(enabled = true)
        val route = router.route(byteArrayOf(0x11, 0x22, 0x33)) as CarLifeAudioRouter.Route.Pcm
        assertEquals(2, route.data.size)
    }

    @Test
    fun emptyFramesAreNeverPlayed() {
        val router = CarLifeAudioRouter(enabled = true)
        assertNull(router.route(ByteArray(0)))
        assertEquals(0L, router.frames)
    }

    @Test
    fun configFallsBackToDefaults() {
        val config = CarLifeAudioConfig.normalize(local = true, rate = 12345, channels = 7)
        assertEquals(CarLifeAudioConfig.DEFAULT_RATE, config.sampleRate)
        assertEquals(2, config.channels)
        assertTrue(config.local)
    }

    @Test
    fun configKeepsValidValues() {
        val config = CarLifeAudioConfig.normalize(local = false, rate = 44100, channels = 1)
        assertEquals(44100, config.sampleRate)
        assertEquals(1, config.channels)
        assertFalse(config.local)
    }

    @Test
    fun configFocusDefaultsOff() {
        val config = CarLifeAudioConfig.normalize(local = true, rate = 48000, channels = 2)
        assertFalse(config.focus)
    }

    @Test
    fun configKeepsExplicitFocusToggle() {
        val config = CarLifeAudioConfig.normalize(local = true, rate = 48000, channels = 2, focus = true)
        assertTrue(config.focus)
    }

    @Test
    fun hexPreviewStopsAt32Bytes() {
        val preview = CarLifeAudioFormat.hexPreview(ByteArray(64) { 0xAB.toByte() })
        assertEquals(64, preview.length)
        assertEquals("ab".repeat(32), preview)
    }
}
