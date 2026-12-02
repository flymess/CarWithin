/*
 * CarWithin - CarLife PCM 声道数推断
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v16: 真机日志里 MEDIA 通道 16bit PCM 的到达速率约 97 KB/s
 * （48 kHz 单声道 = 96 KB/s，立体声 = 192 KB/s），而播放端按默认立体声建轨，
 * 消费速度是供给的两倍 → 持续欠载 → 无声。
 *
 * 这里按"到达字节速率 + 采样率"推断真实声道数：
 *  - 16bit 单声道 = rate × 2 B/s，立体声 = rate × 4 B/s，取中点 rate × 3 B/s 作阈值；
 *  - 48 kHz 下阈值 144000 B/s（≈ 140.6 KiB/s），低于它判 mono，否则 stereo；
 *  - 观察窗口内只判定一次，由调用方决定是否采纳（pref 显式指定时不猜）。
 *
 * 纯逻辑，不碰 Android API，可直接单测。
 */
package com.example.carwithin

/** 由 PCM 字节速率推断声道数（观察窗口内只判定一次）。 */
internal class CarLifeAudioChannelInference(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
) {
    /** 判定结果。 */
    data class Guess(
        val channels: Int,
        val bytesPerSec: Long,
        val threshold: Long,
    ) {
        /** 日志里的 mono / stereo。 */
        val name: String get() = if (channels == 1) "mono" else "stereo"
    }

    private var startMs = -1L
    private var bytes = 0L
    private var decided = false

    /** 是否已经给出过判定。 */
    val hasDecided: Boolean get() = decided

    /**
     * 累计一帧 PCM 负载；返回非 null 表示本次给出了判定（整个生命周期最多一次）。
     *
     * @param size 这一帧的负载字节数。
     * @param nowMs 单调时钟（`SystemClock.elapsedRealtime()`）。
     * @param sampleRate 当前播放采样率。
     */
    fun observe(size: Int, nowMs: Long, sampleRate: Int): Guess? {
        if (decided) return null
        if (startMs < 0) startMs = nowMs
        bytes += size.toLong()
        val elapsed = nowMs - startMs
        if (elapsed < windowMs) return null
        decided = true
        val perSec = bytes * 1000 / elapsed
        val threshold = thresholdFor(sampleRate)
        return Guess(
            channels = if (perSec < threshold) 1 else 2,
            bytesPerSec = perSec,
            threshold = threshold,
        )
    }

    /** 已经由其它证据（如欠载翻转）定过声道后，阻止速率推断再改。 */
    fun markDecided() {
        decided = true
    }

    /** 观察开始以来的平均速率；还没开始观察时返回 0。 */
    fun ratePerSec(nowMs: Long): Long {
        if (startMs < 0 || nowMs <= startMs) return 0L
        return bytes * 1000 / (nowMs - startMs)
    }

    companion object {
        /** 默认观察窗口 2 秒：96 KB/s 下约 190 KB，足够稳定又少一段初始欠载。 */
        const val DEFAULT_WINDOW_MS = 2_000L

        /** 16bit 单声道与立体声的中点：rate × 3 B/s（48 kHz → 144000）。 */
        fun thresholdFor(sampleRate: Int): Long = sampleRate.toLong() * 3L
    }
}
