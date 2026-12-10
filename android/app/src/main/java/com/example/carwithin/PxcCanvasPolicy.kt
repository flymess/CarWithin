/*
 * Encoder canvas policy for the PXC transport.
 */
package com.example.carwithin

/**
 * v14: what the encoder is allowed to do with the negotiated geometry.
 *
 * The encoder canvas may never be larger than the size the dashboard negotiated: a bigger
 * canvas forces the picture to be magnified, and the extra pixels do not fit in the
 * bitrate, so the picture smears while it moves.
 */
internal object PxcCanvasPolicy {

    /** A canvas of this size or smaller is comfortable with the default bitrate. */
    const val SMALL_CANVAS_PIXELS = 800L * 480L

    /**
     * True when the picture has to be magnified to fill the canvas.
     *
     * This is the "upscale" the PXC_ENCODE_SRC line reports: the drawn rectangle is
     * bigger than the source picture in either direction.
     */
    @JvmStatic
    fun isUpscale(
        canvasWidth: Int,
        canvasHeight: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        scale: StreamProfile.Scale,
    ): Boolean {
        if (canvasWidth <= 0 || canvasHeight <= 0 || sourceWidth <= 0 || sourceHeight <= 0) return false
        return when (scale) {
            StreamProfile.Scale.FIT -> canvasWidth > sourceWidth && canvasHeight > sourceHeight
            StreamProfile.Scale.CROP -> canvasWidth > sourceWidth || canvasHeight > sourceHeight
            StreamProfile.Scale.STRETCH -> canvasWidth > sourceWidth || canvasHeight > sourceHeight
        }
    }

    /**
     * The bitrate for a canvas.
     *
     * A small canvas needs nothing more than the requested bitrate. A canvas bigger than
     * 800x480 is raised to the 5 Mbps the upstream streaming contract allows.
     */
    @JvmStatic
    fun bitrateFor(canvasWidth: Int, canvasHeight: Int, requested: Int): Int {
        val wanted = if (isLargeCanvas(canvasWidth, canvasHeight)) PxcSettings.MAX_BITRATE else requested
        return wanted.coerceIn(PxcSettings.MIN_BITRATE, PxcSettings.MAX_BITRATE)
    }

    /**
     * The encoder canvas for a negotiated geometry: exactly the negotiated size, rounded
     * down to even dimensions because H.264 chroma planes need them.
     */
    @JvmStatic
    fun canvasFor(negotiatedWidth: Int, negotiatedHeight: Int): IntArray {
        val w = if (negotiatedWidth > 0) negotiatedWidth else PxcSettings.DEFAULT_SOURCE_WIDTH
        val h = if (negotiatedHeight > 0) negotiatedHeight else PxcSettings.DEFAULT_SOURCE_HEIGHT
        return intArrayOf(w and 1.inv(), h and 1.inv())
    }

    /** Why the bitrate is what it is; goes into the PXC_BITRATE line. */
    @JvmStatic
    fun bitrateBasis(canvasWidth: Int, canvasHeight: Int, bitrate: Int): String =
        if (isLargeCanvas(canvasWidth, canvasHeight))
            "large-canvas-${canvasWidth}x${canvasHeight}-raised-to-${PxcSettings.MAX_BITRATE / 1000}kbps-contract-cap"
        else
            "small-canvas-${canvasWidth}x${canvasHeight}-${bitrate / 1000}kbps-enough"

    private fun isLargeCanvas(canvasWidth: Int, canvasHeight: Int): Boolean =
        canvasWidth.toLong() * canvasHeight.toLong() > SMALL_CANVAS_PIXELS
}
