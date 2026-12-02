/*
 * CarWithin - CarLife 音频焦点策略
 * Copyright (C) 2026 xmz28
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * v17 修订（真机反馈：CarLife 里打开播放开关约 2 秒自动暂停）：
 * 本端 requestAudioFocus 会顶掉同机 CarLife / 音乐 App 的焦点，对方失焦后自行
 * 暂停，MEDIA 通道随即只剩静音帧；旧实现还在 LOSS 后反复重抢焦点，形成
 * “抢焦点 → 对方暂停 → 静音 → 再抢”的循环。
 *
 * 策略（纯逻辑，可单测）：
 *  - pref `carlife_audio_focus` 默认 false：绝不申请焦点；
 *  - 显式开启时：首次播放申请一次，LOSS / LOSS_TRANSIENT 后最多恢复一次；
 *  - 恢复预算用完后一律 GIVE_UP，不再重试，杜绝循环。
 */
package com.example.carwithin

/** 音频焦点申请/恢复决策。 */
internal class CarLifeAudioFocusPolicy(
    val enabled: Boolean,
    private val maxRecoveries: Int = DEFAULT_MAX_RECOVERIES,
) {
    /** 本次决策结果。 */
    enum class Decision {
        /** pref 关闭：不申请焦点。 */
        SKIP_PREF_OFF,

        /** 允许调用 requestAudioFocus。 */
        REQUEST,

        /** 预算用尽：不再申请。 */
        GIVE_UP,
    }

    /** 累计允许的 requestAudioFocus 次数（首次 + 恢复）。 */
    var requestCount = 0
        private set

    private var recoveries = 0

    /** 第一次真正要出声时的决策。 */
    fun onPlaybackStarted(): Decision {
        if (!enabled) return Decision.SKIP_PREF_OFF
        if (requestCount > 0) return Decision.GIVE_UP
        requestCount++
        return Decision.REQUEST
    }

    /** 焦点丢失后的决策：最多恢复 [maxRecoveries] 次。 */
    fun onFocusLost(): Decision {
        if (!enabled) return Decision.SKIP_PREF_OFF
        if (recoveries >= maxRecoveries) return Decision.GIVE_UP
        recoveries++
        requestCount++
        return Decision.REQUEST
    }

    companion object {
        /** 首次申请之外最多允许的恢复次数。 */
        const val DEFAULT_MAX_RECOVERIES = 1
    }
}
