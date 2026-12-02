/*
 * CarWithin - CarLife 音频通道取证
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v15: MEDIA / TTS / VR 三个通道此前在 CarLifeLink.dispatch() 里被直接丢弃，
 * 仪表又没有音频输出设备，于是手机上放音乐、导航播报全都听不到。
 * 这里负责把"收到了什么"记录下来：
 *  - 每个通道统计帧数与字节数；
 *  - 采样打印：每通道前 [sampleFirst] 帧，之后每 [sampleEvery] 帧打一行；
 *  - 行内容含 channel / messageId / body.length / 收到的原始字节 hex / timestamp 与上一帧差值。
 *
 * 解密后的明文只用来判定格式（ADTS 还是 PCM），不打印内容。
 * 纯逻辑，不碰 Android API；MEDIA/TTS/VR 是三个独立读线程，所以方法都加了锁。
 */
package com.example.carwithin

/** CarLife 音频通道的接收统计与采样日志。 */
internal class CarLifeAudioRx(
    private val sampleFirst: Long = DEFAULT_SAMPLE_FIRST,
    private val sampleEvery: Long = DEFAULT_SAMPLE_EVERY,
) {

    private class ChannelStat {
        var frames: Long = 0L
        var bytes: Long = 0L
        var lastTimestamp: Int = Int.MIN_VALUE
    }

    private val lock = Any()
    private val stats = LinkedHashMap<String, ChannelStat>()

    /** 三个音频通道一共收到多少帧。 */
    val totalFrames: Long
        get() = synchronized(lock) { stats.values.sumOf { it.frames } }

    /** 三个音频通道一共收到多少字节。 */
    val totalBytes: Long
        get() = synchronized(lock) { stats.values.sumOf { it.bytes } }

    /**
     * 收到一帧音频。
     *
     * @param channel 通道名（MEDIA / TTS / VR）。
     * @param messageId 帧头里的消息号。
     * @param payload 实际负载（加密时已解密）。
     * @param raw 收到的原始 body 字节（日志只打印它，不打印解密后的明文）。
     * @param decrypted payload 是不是解密后的明文。
     * @param timestamp 帧头里的时间戳。
     * @return 需要写进 PXC_AUDIO_RX 的那一行；这一帧不需要采样时返回 null。
     */
    fun onPacket(
        channel: String,
        messageId: Int,
        payload: ByteArray,
        raw: ByteArray,
        decrypted: Boolean,
        timestamp: Int,
    ): String? = synchronized(lock) {
        val stat = stats.getOrPut(channel) { ChannelStat() }
        stat.frames++
        stat.bytes += raw.size
        val delta = if (stat.lastTimestamp == Int.MIN_VALUE) -1 else timestamp - stat.lastTimestamp
        stat.lastTimestamp = timestamp
        val sampled = stat.frames <= sampleFirst || stat.frames % sampleEvery == 0L
        if (!sampled) return null
        buildString {
            append("channel=").append(channel)
            append(" msg=").append(messageId)
            append(" len=").append(raw.size)
            append(" decLen=").append(payload.size)
            append(" dec=").append(if (decrypted) 1 else 0)
            append(" fmt=").append(formatName(payload))
            append(" hex=").append(CarLifeAudioFormat.hexPreview(raw))
            append(" ts=").append(timestamp)
            append(" dt=").append(delta)
            append(" frames=").append(stat.frames)
            append(" bytes=").append(stat.bytes)
        }
    }

    /** 负载格式的判定结果（只报格式，不报内容）。 */
    private fun formatName(payload: ByteArray): String =
        when (CarLifeAudioFormat.detectMode(payload)) {
            CarLifeAudioFormat.Mode.AAC_ADTS -> "ADTS"
            CarLifeAudioFormat.Mode.PCM_S16LE -> "PCM"
        }

    /** 每通道帧数与字节数汇总，写进 PXC_AUDIO_NONE / PXC_AUDIO_PLAY。 */
    fun summary(): String = synchronized(lock) {
        if (stats.isEmpty()) return "none"
        stats.entries.joinToString(" ") { "${it.key}:frames=${it.value.frames},bytes=${it.value.bytes}" }
    }

    companion object {
        /** 每通道前 10 帧逐帧打印。 */
        const val DEFAULT_SAMPLE_FIRST = 10L

        /** 之后每 100 帧打印一行。 */
        const val DEFAULT_SAMPLE_EVERY = 100L
    }
}
