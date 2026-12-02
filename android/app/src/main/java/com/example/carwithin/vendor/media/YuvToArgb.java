// Derived from CarNine (c) 2026 xiaolu5hao, Apache-2.0. Modified for CarWithin. See bundled notices.
package com.example.carwithin.vendor.media;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * YUV420 → ARGB conversion for the software decode path.
 *
 * <p>The first version read every sample straight out of the codec's ByteBuffer: three
 * absolute {@link ByteBuffer#get(int)} calls per pixel. At 1280x720 that is 2.76 million
 * buffer accesses per frame and ~83 million per second at 30 fps, which is slow enough to
 * starve the frame pipeline on its own.
 *
 * <p>This version copies each plane once into a compact byte[] and then converts from those
 * arrays, so the per-pixel work is plain array indexing. The sampling semantics are
 * unchanged: chroma is taken at (x >> 1, y >> 1) of the source picture and the BT.601
 * limited-range formula is untouched.
 *
 * <p>The instance owns the scratch arrays, so one converter per decoder is enough and no
 * per-frame allocation happens.
 */
public final class YuvToArgb {

    /** One decoded plane: its buffer plus the strides the codec reports for it. */
    public static final class Plane {
        public ByteBuffer buffer;
        public int rowStride;
        public int pixelStride;

        public Plane() {
        }

        public Plane(ByteBuffer buffer, int rowStride, int pixelStride) {
            set(buffer, rowStride, pixelStride);
        }

        public void set(ByteBuffer buffer, int rowStride, int pixelStride) {
            this.buffer = buffer;
            this.rowStride = rowStride;
            this.pixelStride = pixelStride;
        }
    }

    private byte[] luma = new byte[0];
    private byte[] chromaU = new byte[0];
    private byte[] chromaV = new byte[0];
    private byte[] scratch = new byte[0];
    private int[] chromaRow = new int[0];
    private int[] chromaCol = new int[0];

    /**
     * Converts the cropped region of the three planes into ARGB pixels.
     *
     * @param out receives width * height ARGB pixels
     * @return the sum of the luma samples, so the caller can average them
     */
    public long convert(Plane y, Plane u, Plane v, int cropLeft, int cropTop,
            int width, int height, int[] out) {
        // Chroma is sampled at (x >> 1, y >> 1) of the source picture, so the compact chroma
        // plane starts at the first chroma sample the crop can reach.
        final int chromaOriginRow = cropTop >> 1;
        final int chromaOriginCol = cropLeft >> 1;
        final int chromaRows = ((cropTop + height - 1) >> 1) - chromaOriginRow + 1;
        final int chromaCols = ((cropLeft + width - 1) >> 1) - chromaOriginCol + 1;
        final int chromaSize = chromaRows * chromaCols;

        if (luma.length < width * height) luma = new byte[width * height];
        if (chromaU.length < chromaSize) chromaU = new byte[chromaSize];
        if (chromaV.length < chromaSize) chromaV = new byte[chromaSize];
        if (chromaRow.length < height) chromaRow = new int[height];
        if (chromaCol.length < width) chromaCol = new int[width];

        copyPlane(y, cropTop, cropLeft, height, width, luma, width);
        copyPlane(u, chromaOriginRow, chromaOriginCol, chromaRows, chromaCols, chromaU, chromaCols);
        copyPlane(v, chromaOriginRow, chromaOriginCol, chromaRows, chromaCols, chromaV, chromaCols);

        for (int i = 0; i < height; i++) {
            chromaRow[i] = ((cropTop + i) >> 1) - chromaOriginRow;
        }
        for (int i = 0; i < width; i++) {
            chromaCol[i] = ((cropLeft + i) >> 1) - chromaOriginCol;
        }

        long sumY = 0;
        int idx = 0;
        for (int row = 0; row < height; row++) {
            final int yBase = row * width;
            final int uBase = chromaRow[row] * chromaCols;
            for (int col = 0; col < width; col++) {
                final int c = chromaCol[col];
                final int Y = luma[yBase + col] & 0xFF;
                final int U = chromaU[uBase + c] & 0xFF;
                final int V = chromaV[uBase + c] & 0xFF;
                sumY += Y;
                out[idx++] = yuv2rgb(Y, U, V);
            }
        }
        return sumY;
    }

    /**
     * Copies rows x cols samples of one plane into a dense array.
     *
     * <p>A plane with pixelStride 1 is copied in one bulk read per row; a plane with a
     * larger pixel stride is copied in one bulk read per row as well and then sampled, so
     * the number of buffer accesses per frame drops from three per pixel to one per row.
     *
     * <p>The buffer position is the base of the plane: a decoder that returns the chroma
     * planes as two views into one interleaved buffer reports the second plane at
     * position 1.
     */
    private void copyPlane(Plane plane, int originRow, int originCol, int rows, int cols,
            byte[] target, int targetStride) {
        final ByteBuffer buffer = plane.buffer;
        final int rowStride = plane.rowStride;
        final int pixelStride = plane.pixelStride;
        final int base = buffer.position();
        final ByteBuffer view = buffer.duplicate();
        for (int r = 0; r < rows; r++) {
            final int start = base + (originRow + r) * rowStride + originCol * pixelStride;
            final int targetBase = r * targetStride;
            final int available = buffer.limit() - start;
            if (available <= 0) {
                Arrays.fill(target, targetBase, targetBase + cols, (byte) 0);
                continue;
            }
            if (pixelStride == 1) {
                final int length = Math.min(cols, available);
                view.position(start);
                view.get(target, targetBase, length);
                if (length < cols) {
                    Arrays.fill(target, targetBase + length, targetBase + cols, (byte) 0);
                }
            } else {
                final int span = (cols - 1) * pixelStride + 1;
                final int length = Math.min(span, available);
                if (length > scratch.length) scratch = new byte[length];
                view.position(start);
                view.get(scratch, 0, length);
                for (int c = 0; c < cols; c++) {
                    final int offset = c * pixelStride;
                    target[targetBase + c] = offset < length ? scratch[offset] : 0;
                }
            }
        }
    }

    /** BT.601 limited range YUV → ARGB. */
    private static int yuv2rgb(int y, int u, int v) {
        int c = y - 16;
        if (c < 0) {
            c = 0;
        }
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

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }
}
