/*
 * CarWithin - CarLife 音频播放参数与路由决策
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v15: 把"这一帧要不要播、走哪条解码路径"从 Android 播放线程里剥出来，
 * 变成纯逻辑，这样单测不用 AudioTrack / MediaCodec 就能覆盖：
 *  - 开关关闭 → 一帧都不播（route 返回 null）；
 *  - ADTS 帧头 → AAC 路径；
 *  - 其它 → PCM s16le 路径。
 */
package com.example.carwithin

/**
 * 本机播放参数。
 *
 * @param local 是否在手机上本地播放（pref `carlife_audio_local`，默认开）。
 * @param sampleRate PCM 播放采样率（pref `carlife_audio_rate`，默认 48000）。
 * @param channels PCM 播放声道数（pref `carlife_audio_channels`，默认 2）。
 * @param channelsExplicit 用户是否显式写过 `carlife_audio_channels`；v16 的声道自动
 *   推断只在**没有**显式 pref 时启用（pref 覆盖优先）。
 * @param focus v17 修订: 是否申请音频焦点（pref `carlife_audio_focus`，默认关）。
 *   同机 CarLife 会因失焦自行暂停，默认不抢焦点。
 */
internal data class CarLifeAudioConfig(
    val local: Boolean = true,
    val sampleRate: Int = DEFAULT_RATE,
    val channels: Int = DEFAULT_CHANNELS,
    val channelsExplicit: Boolean = false,
    val focus: Boolean = false,
) {
    companion object {
        const val DEFAULT_RATE = 48000
        const val DEFAULT_CHANNELS = 2

        /** 允许的采样率；其它值一律回落到默认。 */
        private val RATES = intArrayOf(8000, 11025, 16000, 22050, 32000, 44100, 48000, 88200, 96000)

        /** 归一化外部输入（偏好设置可能是任意值）。 */
        fun normalize(
            local: Boolean,
            rate: Int,
            channels: Int,
            channelsExplicit: Boolean = false,
            focus: Boolean = false,
        ): CarLifeAudioConfig {
            val safeRate = if (RATES.contains(rate)) rate else DEFAULT_RATE
            val safeChannels = if (channels == 1) 1 else DEFAULT_CHANNELS
            return CarLifeAudioConfig(
                local = local,
                sampleRate = safeRate,
                channels = safeChannels,
                channelsExplicit = channelsExplicit,
                focus = focus,
            )
        }
    }
}

/**
 * 帧路由：决定一帧音频是丢掉、按 AAC 解码，还是按 PCM 直接写 AudioTrack。
 *
 * 只在播放线程里使用，不需要加锁。
 */
internal class CarLifeAudioRouter(val enabled: Boolean) {

    /** 一帧音频的处理方式。 */
    sealed interface Route {
        /**
         * ADTS 封装的 AAC，需要 MediaCodec 解码。
         *
         * @param data 剥掉 ADTS 头之后的裸 AAC 访问单元（解码器吃的是这个）。
         * @param info ADTS 头里读出来的参数；解析不出来时为 null。
         */
        data class Aac(val data: List<ByteArray>, val info: CarLifeAudioFormat.AdtsInfo?) : Route

        /** 裸 PCM s16le，可以直接写 AudioTrack。 */
        data class Pcm(val data: ByteArray) : Route
    }

    /** 最近一帧识别出的模式；null 表示还没收到过帧。 */
    var mode: CarLifeAudioFormat.Mode? = null
        private set

    /** 已路由的帧数（不含被开关丢掉的帧）。 */
    var frames: Long = 0L
        private set

    /**
     * 路由一帧；返回 null 表示这一帧不播（开关关闭或空帧）。
     */
    fun route(frame: ByteArray): Route? {
        if (!enabled || frame.isEmpty()) return null
        val detected = CarLifeAudioFormat.detectMode(frame)
        mode = detected
        frames++
        return when (detected) {
            CarLifeAudioFormat.Mode.AAC_ADTS -> {
                // 解码器要的是裸 AAC，所以在这里就把 ADTS 头剥掉（一包里可能有多帧）。
                val info = CarLifeAudioFormat.adtsInfo(frame)
                Route.Aac(CarLifeAudioFormat.adtsSplit(frame), info)
            }
            CarLifeAudioFormat.Mode.PCM_S16LE -> Route.Pcm(trimToEven(frame))
        }
    }

    /** PCM 是 16 位采样，末尾多出的半个字节丢掉。 */
    private fun trimToEven(frame: ByteArray): ByteArray =
        if (frame.size % 2 == 0) frame else frame.copyOf(frame.size - 1)
}
