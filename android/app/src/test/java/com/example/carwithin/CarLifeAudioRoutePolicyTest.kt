package com.example.carwithin

import com.example.carwithin.CarLifeAudioRoutePolicy.Risk
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v18 音频输出路由策略（纯逻辑）。
 *
 * TYPE_REMOTE_SUBMIX(25) 与名称含 submix/remote/virtual 的设备视为回环可疑。
 */
class CarLifeAudioRoutePolicyTest {

    @Test
    fun remoteSubmixTypeIsLoopSuspect() {
        assertEquals(Risk.LOOP_SUSPECT, CarLifeAudioRoutePolicy.riskOf(25, "AudioTrack"))
    }

    @Test
    fun builtinSpeakerTypeIsNormal() {
        assertEquals(Risk.NORMAL, CarLifeAudioRoutePolicy.riskOf(2, "Speaker"))
    }

    @Test
    fun submixNameIsLoopSuspect() {
        assertEquals(Risk.LOOP_SUSPECT, CarLifeAudioRoutePolicy.riskOf(0, "r_submix"))
    }

    @Test
    fun remoteNameIsLoopSuspectCaseInsensitive() {
        assertEquals(Risk.LOOP_SUSPECT, CarLifeAudioRoutePolicy.riskOf(0, "Remote Audio"))
    }

    @Test
    fun virtualNameIsLoopSuspect() {
        assertEquals(Risk.LOOP_SUSPECT, CarLifeAudioRoutePolicy.riskOf(0, "Virtual Sink"))
    }

    @Test
    fun nullNameWithRegularTypeIsNormal() {
        assertEquals(Risk.NORMAL, CarLifeAudioRoutePolicy.riskOf(2, null))
    }

    @Test
    fun constantMatchesAndroidValue() {
        assertEquals(25, CarLifeAudioRoutePolicy.TYPE_REMOTE_SUBMIX)
    }
}
