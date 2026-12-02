/*
 * v8 accounting for the PXC frame pump.
 *
 * The T-Box dashboard is the media-stream clock: each aux command 114 (dataNext) poll is
 * the dashboard asking for the next access unit, and a dropped poll makes it believe the
 * stream stalled. Real-car v7 evidence: frame#1..#4 went out, the dashboard stopped
 * polling and closed all three ports about 5.3 s after media ready. This class therefore
 * never rejects a poll - it only counts them, so the PXC_PUMP log line can prove
 * droppedRequests=0 while the encoder keeps producing fresh frames.
 */
package com.example.carwithin

import java.util.Locale

internal class PxcPumpStats {

    /** Polls consumed and answered. */
    var sent: Long = 0L
        private set

    /** Identical to [sent] by design: every poll gets an answer. */
    var admittedAll: Long = 0L
        private set

    /** Access units that came out of the encoder in PXC mode. */
    var encoded: Long = 0L
        private set

    /** Answers that repeated the previous access unit because no newer one existed yet. */
    var repeated: Long = 0L
        private set

    /** v7 dropped early polls; v8 never does. Kept in the log line as evidence. */
    val droppedRequests: Long = 0L

    private var windowStartMs = -1L
    private var windowSent = 0L
    private var windowBytes = 0L
    private var windowEncoded = 0L

    fun onEncoded() {
        encoded++
        windowEncoded++
    }

    /**
     * Record one answered poll and, every 60 answers, return the PXC_PUMP diagnostic line.
     * [repeatedFrame] is true when the access unit sent is the same one as the previous
     * answer. The poll itself is always answered - there is no reject path.
     */
    fun onServe(frameBytes: Int, repeatedFrame: Boolean, nowMs: Long): String? {
        if (windowStartMs < 0) windowStartMs = nowMs
        sent++
        admittedAll++
        if (repeatedFrame) repeated++
        windowSent++
        windowBytes += frameBytes
        if (sent % 60 != 0L) return null
        val elapsedMs = (nowMs - windowStartMs).coerceAtLeast(1L)
        val encodedFps = windowEncoded * 1000.0 / elapsedMs
        val avgBytes = windowBytes.toDouble() / windowSent
        val line = String.format(
            Locale.US,
            "PXC_PUMP sent=#%d admittedAll=%d encodedFps=%.1f repeated=%d avgBytes=%.0f droppedRequests=%d",
            sent, admittedAll, encodedFps, repeated, avgBytes, droppedRequests,
        )
        windowStartMs = nowMs
        windowSent = 0L
        windowBytes = 0L
        windowEncoded = 0L
        return line
    }
}
