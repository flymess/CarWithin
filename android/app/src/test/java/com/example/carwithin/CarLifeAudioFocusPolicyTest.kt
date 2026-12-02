package com.example.carwithin

import com.example.carwithin.CarLifeAudioFocusPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v17 修订音频焦点策略（纯逻辑）。
 *
 * pref 关闭（默认）时绝不申请焦点；开启时首次申请一次，失焦后最多恢复一次。
 */
class CarLifeAudioFocusPolicyTest {

    @Test
    fun disabledNeverRequestsFocus() {
        val policy = CarLifeAudioFocusPolicy(enabled = false)
        assertEquals(Decision.SKIP_PREF_OFF, policy.onPlaybackStarted())
        assertEquals(Decision.SKIP_PREF_OFF, policy.onFocusLost())
        assertEquals(Decision.SKIP_PREF_OFF, policy.onFocusLost())
        assertEquals(0, policy.requestCount)
    }

    @Test
    fun enabledRequestsOnceOnPlayback() {
        val policy = CarLifeAudioFocusPolicy(enabled = true)
        assertEquals(Decision.REQUEST, policy.onPlaybackStarted())
        assertEquals(1, policy.requestCount)
        // 播放线程重复调用也只能申请一次
        assertEquals(Decision.GIVE_UP, policy.onPlaybackStarted())
        assertEquals(1, policy.requestCount)
    }

    @Test
    fun focusLossAllowsExactlyOneRecoveryThenGivesUp() {
        val policy = CarLifeAudioFocusPolicy(enabled = true)
        assertEquals(Decision.REQUEST, policy.onPlaybackStarted())
        assertEquals(Decision.REQUEST, policy.onFocusLost())
        assertEquals(2, policy.requestCount)
        assertEquals(Decision.GIVE_UP, policy.onFocusLost())
        assertEquals(Decision.GIVE_UP, policy.onFocusLost())
        assertEquals(2, policy.requestCount)
    }

    @Test
    fun recoveryBudgetCanBeZero() {
        val policy = CarLifeAudioFocusPolicy(enabled = true, maxRecoveries = 0)
        assertEquals(Decision.REQUEST, policy.onPlaybackStarted())
        assertEquals(Decision.GIVE_UP, policy.onFocusLost())
        assertEquals(1, policy.requestCount)
    }

    @Test
    fun defaultRecoveryBudgetIsOne() {
        assertEquals(1, CarLifeAudioFocusPolicy.DEFAULT_MAX_RECOVERIES)
    }
}
