package com.example.carwithin

import com.example.carwithin.CarLifeAudioWriteRetry.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v16 write() 返回 0 的恢复策略（纯逻辑）。
 *
 * 顺序：原地重试 3 次 → （不在 PLAYING 则先 play()）→ 重建轨道 → 仍失败则放弃本帧剩余数据。
 * 任一 write 成功即清零，下一次故障重新走完整流程。
 */
class CarLifeAudioWriteRetryTest {

    @Test
    fun retriesThreeTimesThenRecreatesWhenAlreadyPlaying() {
        val policy = CarLifeAudioWriteRetry()
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RECREATE, policy.onZero(playing = true))
        assertEquals(4, policy.zeroCount)
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.ABORT, policy.onZero(playing = true))
        assertEquals(8, policy.zeroCount)
    }

    @Test
    fun replaysFirstWhenTheTrackIsNotPlaying() {
        val policy = CarLifeAudioWriteRetry()
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.REPLAY, policy.onZero(playing = false))
        assertEquals(4, policy.zeroCount)
        // play() 后仍然写 0，且一直没进入 PLAYING → 重建轨道
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RECREATE, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = false))
        assertEquals(Action.ABORT, policy.onZero(playing = false))
    }

    @Test
    fun replayThatWorksLeadsToRecreateOnTheNextRound() {
        val policy = CarLifeAudioWriteRetry()
        policy.onZero(playing = false)
        policy.onZero(playing = false)
        policy.onZero(playing = false)
        assertEquals(Action.REPLAY, policy.onZero(playing = false))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        // 已经在播还持续写 0 → 不能再靠 play()，直接重建
        assertEquals(Action.RECREATE, policy.onZero(playing = true))
    }

    @Test
    fun successResetsSoTheNextFaultGetsFullRecovery() {
        val policy = CarLifeAudioWriteRetry()
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        policy.onSuccess()
        assertEquals(0, policy.zeroCount)
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(1, policy.zeroCount)
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RECREATE, policy.onZero(playing = true))
    }

    @Test
    fun customRetryBudgetIsRespected() {
        val policy = CarLifeAudioWriteRetry(maxRetriesPerPhase = 1)
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.RECREATE, policy.onZero(playing = true))
        assertEquals(Action.RETRY, policy.onZero(playing = true))
        assertEquals(Action.ABORT, policy.onZero(playing = true))
    }

    @Test
    fun defaultRetryBudgetIsThree() {
        assertEquals(3, CarLifeAudioWriteRetry.DEFAULT_MAX_RETRIES)
    }
}
