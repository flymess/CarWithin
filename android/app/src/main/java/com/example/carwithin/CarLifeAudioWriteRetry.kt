/*
 * CarWithin - CarLife AudioTrack.write() 返回 0 的恢复策略
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v16: 真机日志出现 `PXC_AUDIO_PLAY pcm write returned 0`。MODE_STREAM 下返回 0
 * 通常是轨道不在 PLAYING（被暂停/停止）或缓冲状态异常；v15 直接丢弃剩余数据，
 * 数据越丢越多自然无声。
 *
 * 策略（纯逻辑，可单测）：
 *  1. 先原地重试（每阶段最多 3 次，播放线程每次 sleep 5ms）；
 *  2. 仍为 0：轨道不在 PLAYING 就先 play()（REPLAY），否则直接重建（RECREATE）；
 *  3. 重建后再失败则放弃本帧剩余数据（ABORT，记 WARN），避免死循环。
 * 任一 write 成功即清零，下一次故障重新走完整流程。
 */
package com.example.carwithin

/** write 连续返回 0 时的动作状态机。 */
internal class CarLifeAudioWriteRetry(
    private val maxRetriesPerPhase: Int = DEFAULT_MAX_RETRIES,
) {
    /** 下一步动作。 */
    enum class Action {
        /** 原地重试当前剩余数据。 */
        RETRY,

        /** 轨道不在 PLAYING：先 play() 再重试。 */
        REPLAY,

        /** 重建 AudioTrack 再重试。 */
        RECREATE,

        /** 恢复失败：放弃本帧剩余数据。 */
        ABORT,
    }

    /** 本次连续 0 写入的累计次数（从上次成功算起），用于日志 count=。 */
    var zeroCount = 0
        private set

    private var phaseZeros = 0
    private var replayed = false
    private var recreated = false

    /** 写入成功后清零，下一次故障重新走完整恢复流程。 */
    fun onSuccess() {
        zeroCount = 0
        phaseZeros = 0
        replayed = false
        recreated = false
    }

    /**
     * 记录一次 write 返回 0。
     *
     * @param playing 当前 AudioTrack 是否处于 PLAYING。
     * @return 调用方下一步该做的事。
     */
    fun onZero(playing: Boolean): Action {
        zeroCount++
        phaseZeros++
        if (phaseZeros <= maxRetriesPerPhase) return Action.RETRY
        if (!playing && !replayed) {
            replayed = true
            phaseZeros = 0
            return Action.REPLAY
        }
        if (!recreated) {
            recreated = true
            phaseZeros = 0
            return Action.RECREATE
        }
        return Action.ABORT
    }

    companion object {
        /** 每阶段原地重试次数。 */
        const val DEFAULT_MAX_RETRIES = 3
    }
}
