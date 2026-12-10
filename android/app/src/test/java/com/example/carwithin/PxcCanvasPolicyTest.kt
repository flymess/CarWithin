package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v14: the encoder canvas may never be larger than the geometry the dashboard negotiated.
 *
 * The 250RR negotiates 800x480 (PXC_CAPTURE: width_u16@0=800 height_u16@2=480). v13 encoded
 * a 1280x720 canvas, magnified the 848x480 picture onto it and let 4.5 Mbps pay for the
 * extra pixels — the picture smeared while it moved.
 */
class PxcCanvasPolicyTest {

    @Test
    fun theCanvasIsTheNegotiatedSize() {
        val canvas = PxcCanvasPolicy.canvasFor(800, 480)
        assertEquals(800, canvas[0])
        assertEquals(480, canvas[1])
    }

    @Test
    fun theCanvasIsEvenAndUsable() {
        val canvas = PxcCanvasPolicy.canvasFor(1023, 721)
        assertEquals(0, canvas[0] % 2)
        assertEquals(0, canvas[1] % 2)
        assertTrue("width ${canvas[0]}", canvas[0] <= 1023)
        assertTrue("height ${canvas[1]}", canvas[1] <= 721)
        assertTrue(canvas[0] >= 64)
        assertTrue(canvas[1] >= 64)
    }

    @Test
    fun anUnknownNegotiatedSizeFallsBackToTheSourceDefaults() {
        val canvas = PxcCanvasPolicy.canvasFor(0, 0)
        assertEquals(PxcSettings.DEFAULT_SOURCE_WIDTH, canvas[0])
        assertEquals(PxcSettings.DEFAULT_SOURCE_HEIGHT, canvas[1])
    }

    @Test
    fun theNegotiatedCanvasDoesNotMagnifyTheSource() {
        // 848x480 CarLife picture into the 800x480 canvas the dashboard negotiated:
        // CROP cuts 24px on each side instead of magnifying the picture.
        assertFalse(
            PxcCanvasPolicy.isUpscale(800, 480, 848, 480, StreamProfile.Scale.CROP),
        )
        assertFalse(
            PxcCanvasPolicy.isUpscale(800, 480, 848, 480, StreamProfile.Scale.FIT),
        )
    }

    @Test
    fun aMagnifiedCanvasIsReportedAsUpscale() {
        // The v13 bug: an 848x480 picture magnified onto the 1280x720 placeholder.
        assertTrue(
            PxcCanvasPolicy.isUpscale(1280, 720, 848, 480, StreamProfile.Scale.CROP),
        )
        // A source smaller than the canvas is magnified too, in every scale mode.
        assertTrue(
            PxcCanvasPolicy.isUpscale(800, 480, 640, 480, StreamProfile.Scale.CROP),
        )
        assertTrue(
            PxcCanvasPolicy.isUpscale(800, 480, 640, 480, StreamProfile.Scale.STRETCH),
        )
    }

    @Test
    fun aSmallCanvasKeepsTheRequestedBitrate() {
        assertEquals(4_500_000, PxcCanvasPolicy.bitrateFor(800, 480, 4_500_000))
        assertEquals(4_500_000, PxcCanvasPolicy.bitrateFor(800, 384, 4_500_000))
    }

    @Test
    fun aLargeCanvasIsRaisedToTheContractCap() {
        // 5 Mbps is the upper bound of the upstream 2-5 Mbps streaming contract.
        assertEquals(5_000_000, PxcCanvasPolicy.bitrateFor(1280, 720, 4_500_000))
        assertEquals(5_000_000, PxcCanvasPolicy.bitrateFor(1280, 720, 2_000_000))
        assertTrue(PxcCanvasPolicy.bitrateFor(1280, 720, 4_500_000) <= PxcSettings.MAX_BITRATE)
        assertTrue(PxcCanvasPolicy.bitrateFor(800, 480, 4_500_000) >= PxcSettings.MIN_BITRATE)
    }

    @Test
    fun theBitrateBasisNamesTheReason() {
        assertTrue(PxcCanvasPolicy.bitrateBasis(800, 480, 4_500_000).contains("enough"))
        assertTrue(PxcCanvasPolicy.bitrateBasis(1280, 720, 5_000_000).contains("cap"))
    }
}
