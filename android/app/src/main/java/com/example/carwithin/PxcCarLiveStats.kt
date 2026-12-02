/*
 * v13: CarLife preview throughput counters.
 *
 * The v13 problem report was "CarLife looks laggy, maybe a few frames per second" with no
 * instrument connected, so nothing in the log could tell whether the phone stopped sending
 * frames or the local decode was too slow. This class keeps both numbers and prints them
 * together every [intervalMs].
 *
 * Every number in a line is a rate over the last window (frames per second), so two lines
 * can be compared directly:
 *  - received low  -> the phone is not sending frames (CarLife side problem)
 *  - decodeMsAvg high -> our own decode pipeline is the bottleneck
 */
package com.example.carwithin

import java.util.Locale

internal class PxcCarLiveStats(private val intervalMs: Long = DEFAULT_INTERVAL_MS) {

    private var received = 0L
    private var decoded = 0L
    private var decodeNanos = 0L
    private var started = false
    private var windowStartMs = 0L
    private var windowReceived = 0L
    private var windowDecoded = 0L
    private var windowDecodeNanos = 0L
    private var windowRendered = 0L

    /** One frame arrived from the phone. */
    fun onFrameReceived() {
        received++
    }

    /** One frame went through the local decode pipeline; [nanos] is what that cost us. */
    fun onFrameDecoded(nanos: Long) {
        decoded++
        decodeNanos += nanos
    }

    /**
     * Builds the stats line once per [intervalMs] and null in between.
     *
     * [renderedTotal] is the number of frames the preview surface has shown so far.
     */
    fun line(nowMs: Long, renderedTotal: Long, width: Int, height: Int, sourceFps: Int): String? {
        if (!started) {
            started = true
            windowStartMs = nowMs
            windowReceived = received
            windowDecoded = decoded
            windowDecodeNanos = decodeNanos
            windowRendered = renderedTotal
            return null
        }
        val elapsed = nowMs - windowStartMs
        if (elapsed < intervalMs) return null
        val receivedDelta = received - windowReceived
        val decodedDelta = decoded - windowDecoded
        val renderedDelta = renderedTotal - windowRendered
        val decodeMsAvg = if (decodedDelta > 0) {
            (decodeNanos - windowDecodeNanos).toDouble() / 1_000_000.0 / decodedDelta
        } else {
            0.0
        }
        windowStartMs = nowMs
        windowReceived = received
        windowDecoded = decoded
        windowDecodeNanos = decodeNanos
        windowRendered = renderedTotal
        return String.format(
            Locale.ROOT,
            "PXC_CARLIVE_STATS received=%.1f decoded=%.1f renderedFps=%.1f sourceFps=%d width=%d height=%d decodeMsAvg=%.2f",
            receivedDelta * 1000.0 / elapsed,
            decodedDelta * 1000.0 / elapsed,
            renderedDelta * 1000.0 / elapsed,
            sourceFps,
            width,
            height,
            decodeMsAvg,
        )
    }

    companion object {
        const val DEFAULT_INTERVAL_MS = 5_000L
    }
}
