package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v12: PXC_KEEPALIVE lines are emitted only on state change or every 30s; others are suppressed.
 */
class PxcKeepaliveLogPolicyTest {

    @Test
    fun logsOnFirstCall() {
        val policy = PxcKeepaliveLogPolicy(intervalMs = 30_000L)
        val d = policy.onStatus("ok", "ok", nowMs = 1000L)
        assertTrue(d.shouldLog)
        assertEquals(0L, d.suppressed)
    }

    @Test
    fun suppressesWhileUnchangedWithinInterval() {
        val policy = PxcKeepaliveLogPolicy(intervalMs = 30_000L)
        assertTrue(policy.onStatus("ok", "ok", 1000L).shouldLog)
        // unchanged, <30s: suppressed
        repeat(5) { i ->
            val d = policy.onStatus("ok", "ok", 1000L + (i + 1) * 1000L)
            assertFalse("should be suppressed at +${(i + 1) * 1000}ms", d.shouldLog)
        }
    }

    @Test
    fun logsOnStateChangeImmediately() {
        val policy = PxcKeepaliveLogPolicy(intervalMs = 30_000L)
        assertTrue(policy.onStatus("ok", "ok", 1000L).shouldLog)
        // change at +1s -> log immediately
        val d = policy.onStatus("fail", "ok", 2000L)
        assertTrue(d.shouldLog)
        assertEquals(0L, d.suppressed)
    }

    @Test
    fun logsAfterIntervalWhenUnchanged() {
        val policy = PxcKeepaliveLogPolicy(intervalMs = 30_000L)
        assertTrue(policy.onStatus("ok", "ok", 1000L).shouldLog)
        // +29s still suppressed (< 30s since last emit at 1000)
        val d29 = policy.onStatus("ok", "ok", 30_000L)
        assertFalse(d29.shouldLog)
        // +30s from last emit -> logs with suppressed count (only +29s was suppressed)
        val d30 = policy.onStatus("ok", "ok", 31_000L)
        assertTrue(d30.shouldLog)
        assertEquals(1L, d30.suppressed)
    }

    @Test
    fun reportsSuppressedCountOnEmit() {
        val policy = PxcKeepaliveLogPolicy(intervalMs = 30_000L)
        assertTrue(policy.onStatus("fail", "fail", 0L).shouldLog)
        // skip 3 times
        assertFalse(policy.onStatus("fail", "fail", 1000L).shouldLog)
        assertFalse(policy.onStatus("fail", "fail", 2000L).shouldLog)
        assertFalse(policy.onStatus("fail", "fail", 3000L).shouldLog)
        // change -> emit with suppressed=3
        val d = policy.onStatus("ok", "fail", 4000L)
        assertTrue(d.shouldLog)
        assertEquals(3L, d.suppressed)
    }
}
