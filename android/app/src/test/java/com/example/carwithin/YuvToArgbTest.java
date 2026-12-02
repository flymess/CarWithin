package com.example.carwithin;

import com.example.carwithin.vendor.media.YuvToArgb;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * v13: the batched YUV → ARGB conversion must be pixel-identical to the per-pixel
 * implementation it replaced (three absolute ByteBuffer reads per pixel).
 *
 * <p>The reference below is the original inner loop, copied from the v12
 * H264Decoder.render(), with one addition: the plane's buffer position is honoured, because
 * a decoder may hand out the two chroma planes as two views into one interleaved buffer.
 */
public class YuvToArgbTest {

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int yuv2rgbRef(int y, int u, int v) {
        int c = y - 16;
        if (c < 0) c = 0;
        int d = u - 128;
        int e = v - 128;
        int r = (298 * c + 409 * e + 128) >> 8;
        int g = (298 * c - 100 * d - 208 * e + 128) >> 8;
        int b = (298 * c + 516 * d + 128) >> 8;
        r = clamp(r);
        g = clamp(g);
        b = clamp(b);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** One synthetic plane: the raw bytes plus the strides the decoder would report. */
    private static final class Spec {
        byte[] data;
        int base;
        int rowStride;
        int pixelStride;
    }

    /** The synthetic picture: a crop region of w x h inside a slightly larger frame. */
    private static final class Picture {
        Spec y = new Spec();
        Spec u = new Spec();
        Spec v = new Spec();
        int cropLeft;
        int cropTop;
        int width;
        int height;
    }

    /** A conversion result: the pixels plus the luma sum the decoder averages. */
    private static final class Result {
        int[] argb;
        long sumY;
    }

    /** Planar YUV420 with padded rows. */
    private static Picture planar(int w, int h, int cropLeft, int cropTop, int pad, long seed) {
        Picture p = new Picture();
        p.cropLeft = cropLeft;
        p.cropTop = cropTop;
        p.width = w;
        p.height = h;
        Random r = new Random(seed);
        p.y.data = new byte[((cropTop + h) * (w + pad)) + cropLeft + w];
        p.y.base = 0;
        p.y.rowStride = w + pad;
        p.y.pixelStride = 1;
        int uvRows = ((cropTop + h) >> 1) + 1;
        p.u.data = new byte[(uvRows * (w / 2 + pad)) + (cropLeft >> 1) + (w / 2) + 2];
        p.v.data = new byte[(uvRows * (w / 2 + pad)) + (cropLeft >> 1) + (w / 2) + 2];
        p.u.base = 0;
        p.v.base = 0;
        p.u.rowStride = w / 2 + pad;
        p.v.rowStride = w / 2 + pad;
        p.u.pixelStride = 1;
        p.v.pixelStride = 1;
        r.nextBytes(p.y.data);
        r.nextBytes(p.u.data);
        r.nextBytes(p.v.data);
        return p;
    }

    /** Semi-planar chroma: U and V are two views into one interleaved buffer. */
    private static Picture semiPlanar(int w, int h, int cropLeft, int cropTop, long seed) {
        Picture p = new Picture();
        p.cropLeft = cropLeft;
        p.cropTop = cropTop;
        p.width = w;
        p.height = h;
        Random r = new Random(seed);
        p.y.data = new byte[((cropTop + h) * w) + cropLeft + w];
        p.y.base = 0;
        p.y.rowStride = w;
        p.y.pixelStride = 1;
        int uvRows = ((cropTop + h) >> 1) + 1;
        byte[] uv = new byte[uvRows * w + 4];
        r.nextBytes(p.y.data);
        r.nextBytes(uv);
        p.u.data = uv;
        p.v.data = uv;
        p.u.base = 0;
        p.v.base = 1;
        p.u.rowStride = w;
        p.v.rowStride = w;
        p.u.pixelStride = 2;
        p.v.pixelStride = 2;
        return p;
    }

    /** The v12 inner loop, kept as the equivalence oracle. */
    private static Result convertReference(Picture p) {
        int[] argb = new int[p.width * p.height];
        int idx = 0;
        long sumY = 0;
        for (int y = 0; y < p.height; y++) {
            int sourceY = p.cropTop + y;
            int yBase = p.y.base + sourceY * p.y.rowStride;
            int uBase = p.u.base + (sourceY >> 1) * p.u.rowStride;
            int vBase = p.v.base + (sourceY >> 1) * p.v.rowStride;
            for (int x = 0; x < p.width; x++) {
                int sourceX = p.cropLeft + x;
                int Y = p.y.data[yBase + sourceX * p.y.pixelStride] & 0xFF;
                int U = p.u.data[uBase + (sourceX >> 1) * p.u.pixelStride] & 0xFF;
                int V = p.v.data[vBase + (sourceX >> 1) * p.v.pixelStride] & 0xFF;
                sumY += Y;
                argb[idx++] = yuv2rgbRef(Y, U, V);
            }
        }
        Result result = new Result();
        result.argb = argb;
        result.sumY = sumY;
        return result;
    }

    private static Result convertBatch(Picture p) {
        ByteBuffer yb = ByteBuffer.wrap(p.y.data);
        yb.position(p.y.base);
        ByteBuffer ub = ByteBuffer.wrap(p.u.data);
        ub.position(p.u.base);
        ByteBuffer vb = ByteBuffer.wrap(p.v.data);
        vb.position(p.v.base);
        YuvToArgb converter = new YuvToArgb();
        YuvToArgb.Plane yp = new YuvToArgb.Plane(yb, p.y.rowStride, p.y.pixelStride);
        YuvToArgb.Plane up = new YuvToArgb.Plane(ub, p.u.rowStride, p.u.pixelStride);
        YuvToArgb.Plane vp = new YuvToArgb.Plane(vb, p.v.rowStride, p.v.pixelStride);
        Result result = new Result();
        result.argb = new int[p.width * p.height];
        result.sumY = converter.convert(yp, up, vp, p.cropLeft, p.cropTop, p.width, p.height, result.argb);
        return result;
    }

    private static void assertEquivalent(Picture p) {
        Result expected = convertReference(p);
        Result actual = convertBatch(p);
        assertEquals(expected.sumY, actual.sumY);
        assertArrayEquals(expected.argb, actual.argb);
    }

    @Test
    public void tightPackedPlanes() {
        assertEquivalent(planar(16, 16, 0, 0, 0, 12345L));
    }

    @Test
    public void paddedRowsAndCropOffset() {
        assertEquivalent(planar(64, 36, 2, 1, 5, 6789L));
    }

    @Test
    public void theNegotiatedCanvasSize() {
        assertEquivalent(planar(800, 480, 0, 0, 16, 42L));
    }

    @Test
    public void oddDimensionsAndCropOffset() {
        assertEquivalent(planar(37, 21, 3, 3, 2, 99L));
    }

    @Test
    public void semiPlanarChromaSharesOneBuffer() {
        assertEquivalent(semiPlanar(64, 36, 2, 1, 31337L));
    }

    @Test
    public void theConverterReusesItsScratchArrays() {
        Picture p = planar(32, 32, 0, 0, 4, 7L);
        ByteBuffer yb = ByteBuffer.wrap(p.y.data);
        ByteBuffer ub = ByteBuffer.wrap(p.u.data);
        ByteBuffer vb = ByteBuffer.wrap(p.v.data);
        YuvToArgb converter = new YuvToArgb();
        YuvToArgb.Plane yp = new YuvToArgb.Plane(yb, p.y.rowStride, p.y.pixelStride);
        YuvToArgb.Plane up = new YuvToArgb.Plane(ub, p.u.rowStride, p.u.pixelStride);
        YuvToArgb.Plane vp = new YuvToArgb.Plane(vb, p.v.rowStride, p.v.pixelStride);
        int[] first = new int[p.width * p.height];
        int[] second = new int[p.width * p.height];
        converter.convert(yp, up, vp, 0, 0, p.width, p.height, first);
        converter.convert(yp, up, vp, 0, 0, p.width, p.height, second);
        assertArrayEquals(first, second);
    }
}
