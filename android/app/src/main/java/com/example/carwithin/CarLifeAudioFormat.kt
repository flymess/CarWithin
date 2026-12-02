/*
 * CarWithin - CarLife 音频帧格式识别
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v15: CarLife 的 MEDIA / TTS / VR 三个通道各自带 12 字节帧头，body 是音频负载。
 * 真机上负载格式未知（可能是 ADTS 封装的 AAC，也可能是裸 PCM），所以播放端按帧头自识别：
 *  - ADTS：byte0 == 0xFF 且 (byte1 & 0xF6) == 0xF0（同步字 0xFFF 且 layer == 0）；
 *  - 其余一律按 PCM s16le 处理。
 *
 * 这里只放纯逻辑，不碰任何 Android API，方便 JVM 单测直接跑。
 */
package com.example.carwithin

/** CarLife 音频负载的格式判定与预览工具（纯逻辑）。 */
internal object CarLifeAudioFormat {

    /** 采样日志里打印的十六进制字节数。 */
    const val PREVIEW_BYTES = 32

    /** 播放模式：ADTS 封装的 AAC，或裸 PCM s16le。 */
    enum class Mode { AAC_ADTS, PCM_S16LE }

    /** ADTS 头里解析出来的采样率与声道信息；解析不出来时字段为 null。 */
    data class AdtsInfo(
        val profile: Int,
        val audioObjectType: Int,
        val sampleRateIndex: Int,
        val sampleRate: Int?,
        val channelConfig: Int,
        val channels: Int?,
        val headerLength: Int,
        val frameLength: Int?,
    )

    /** ADTS 帧头判定：0xFF 且 (b1 & 0xF6) == 0xF0。 */
    fun isAdts(frame: ByteArray): Boolean {
        if (frame.size < 2) return false
        val b0 = frame[0].toInt() and 0xFF
        val b1 = frame[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xF6) == 0xF0
    }

    /** 按帧头选择播放模式。 */
    fun detectMode(frame: ByteArray): Mode = if (isAdts(frame)) Mode.AAC_ADTS else Mode.PCM_S16LE

    /**
     * 解析 ADTS 头里的采样率索引与声道配置。
     *
     * byte1: syncword(4) | ID(1) | layer(2) | protection_absent(1)
     * byte2: profile(2) | sampling_frequency_index(4) | private(1) | channel_config 高位(1)
     * byte3: channel_config 低位(2) | ... | frame_length 高 2 位
     * byte4/5: frame_length 的中间 8 位与低 3 位
     */
    fun adtsInfo(frame: ByteArray): AdtsInfo? = adtsInfoAt(frame, 0)

    /** 解析从 [offset] 开始的一个 ADTS 头。 */
    private fun adtsInfoAt(frame: ByteArray, offset: Int): AdtsInfo? {
        if (offset < 0 || offset + 7 > frame.size) return null
        val b0 = frame[offset].toInt() and 0xFF
        val b1 = frame[offset + 1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return null
        val b2 = frame[offset + 2].toInt() and 0xFF
        val b3 = frame[offset + 3].toInt() and 0xFF
        val b4 = frame[offset + 4].toInt() and 0xFF
        val b5 = frame[offset + 5].toInt() and 0xFF
        val profile = (b2 ushr 6) and 0x03
        val rateIndex = (b2 ushr 2) and 0x0F
        val channelConfig = ((b2 and 0x01) shl 2) or ((b3 ushr 6) and 0x03)
        val rate = SAMPLE_RATES.getOrNull(rateIndex)
        val channels = if (channelConfig == 0) null else CHANNEL_COUNTS.getOrNull(channelConfig)
        // protection_absent = 0 时头尾各带 2 字节 CRC。
        val headerLength = if (b1 and 0x01 == 1) 7 else 9
        val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 and 0xE0) ushr 5)
        return AdtsInfo(
            profile = profile,
            audioObjectType = profile + 1,
            sampleRateIndex = rateIndex,
            sampleRate = rate,
            channelConfig = channelConfig,
            channels = channels,
            headerLength = headerLength,
            frameLength = if (frameLength > headerLength) frameLength else null,
        )
    }

    /**
     * 去掉 ADTS 头，得到裸 AAC 访问单元。
     *
     * MediaCodec 的 `audio/mp4a-latm` 解码器吃的是裸 AAC，不是带 ADTS 头的流，
     * 所以喂进解码器之前要把头剥掉。
     */
    fun adtsPayload(frame: ByteArray): ByteArray? {
        val info = adtsInfo(frame) ?: return null
        val header = info.headerLength
        if (frame.size <= header) return null
        val length = info.frameLength
        val end = if (length != null && length <= frame.size) length else frame.size
        return frame.copyOfRange(header, end)
    }

    /**
     * 把一包 ADTS 数据拆成若干裸 AAC 访问单元。
     *
     * 一包里可能只有一帧，也可能连着好几帧（ADTS 头里带帧长，可以自己走）。
     * 头解析不出来时按"一整包都是负载"处理，不丢内容。
     */
    fun adtsSplit(frame: ByteArray): List<ByteArray> {
        val units = ArrayList<ByteArray>()
        var offset = 0
        while (offset < frame.size) {
            val info = adtsInfoAt(frame, offset) ?: break
            val length = info.frameLength
            if (length == null || offset + length > frame.size) break
            units.add(frame.copyOfRange(offset + info.headerLength, offset + length))
            offset += length
        }
        if (units.isNotEmpty()) return units
        val payload = adtsPayload(frame) ?: return emptyList()
        return listOf(payload)
    }

    /**
     * 由 ADTS 头拼出 AudioSpecificConfig（csd-0）。
     *
     * 采样率索引 0x0F（显式频率）或声道配置 0（由 AOT 决定）时无法用两字节表达，返回 null。
     */
    fun audioSpecificConfig(info: AdtsInfo): ByteArray? {
        if (info.sampleRateIndex == 0x0F || info.channelConfig == 0) return null
        val b0 = ((info.audioObjectType and 0x1F) shl 3) or ((info.sampleRateIndex ushr 1) and 0x07)
        val b1 = ((info.sampleRateIndex and 0x01) shl 7) or ((info.channelConfig and 0x0F) shl 3)
        return byteArrayOf(b0.toByte(), b1.toByte())
    }

    /** 前 [limit] 字节的小写十六进制预览；用于 PXC_AUDIO_RX 取证。 */
    fun hexPreview(frame: ByteArray, limit: Int = PREVIEW_BYTES): String {
        val n = minOf(limit, frame.size)
        if (n <= 0) return ""
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) {
            val v = frame[i].toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /** ADTS sampling_frequency_index 表。 */
    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )

    /** ADTS channel_configuration 表；下标 0 表示"由 AOT 决定"，无法直接用。 */
    private val CHANNEL_COUNTS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 8)
}
