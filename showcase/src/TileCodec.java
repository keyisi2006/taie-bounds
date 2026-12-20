/**
 * 8 by 4 indexed-color tiles. Each row occupies one 32-bit word with the
 * leftmost pixel in the low nibble. A palette contains sixteen ARGB colors.
 */
public final class TileCodec {
    private static final int WIDTH = 8;
    private static final int HEIGHT = 4;
    private static final int COLORS = 16;

    private TileCodec() {}

    private static int extract(int bits, int x) {
        return (bits >>> (4 * x)) & 15;
    }

    private static int insert(int bits, int x, int value) {
        int shift = 4 * x;
        return (bits & ~(15 << shift)) | ((value & 15) << shift);
    }

    /** Encode a tile, rejecting color indices outside the palette. */
    public static int[] pack(int[] pixels) {
        if (pixels.length != WIDTH * HEIGHT) return new int[0];
        int[] rows = new int[HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            int bits = 0;
            for (int x = 0; x < WIDTH; x++) {
                int value = pixels[WIDTH * y + x];
                if (value < 0 || value >= COLORS) return new int[0];
                bits = insert(bits, x, value);
            }
            rows[y] = bits;
        }
        return rows;
    }

    /** Expand to palette indices. No color table is needed for this operation. */
    public static int[] unpack(int[] rows) {
        if (rows.length != HEIGHT) return new int[0];
        int[] pixels = new int[WIDTH * HEIGHT];
        for (int y = 0; y < HEIGHT; y++) {
            int bits = rows[y];
            for (int x = 0; x < WIDTH; x++)
                pixels[WIDTH * y + x] = extract(bits, x);
        }
        return pixels;
    }

    /** Decode one tile from a larger stream. Subtract before comparing offsets. */
    public static int[] load(int[] stream, int offset) {
        if (offset < 0 || offset > stream.length - HEIGHT) return new int[0];
        int[] tile = new int[HEIGHT];
        for (int i = 0; i < HEIGHT; i++) tile[i] = stream[offset + i];
        return tile;
    }

    /** Return zero (transparent) outside the image. */
    public static int sample(int[] rows, int[] palette, int x, int y) {
        if (rows.length != HEIGHT || palette.length != COLORS) return 0;
        if (x < 0 || x >= WIDTH || y < 0 || y >= HEIGHT) return 0;
        int bits = rows[y];
        return palette[extract(bits, x)];
    }

    /** Decode a contiguous span into a scanline, clipping it at the right edge. */
    public static int blit(int[] rows, int[] palette, int y, int[] out, int start) {
        if (rows.length != HEIGHT || palette.length != COLORS) return 0;
        if (y < 0 || y >= HEIGHT || start < 0 || start >= out.length) return 0;
        int bits = rows[y];
        int count = 0;
        while (count < WIDTH && count < out.length - start) {
            int color = palette[extract(bits, count)];
            out[start + count] = color;
            count++;
        }
        return count;
    }

    /** Rotate the palette so that the original first index moves to offset. */
    public static int[] cycle(int[] palette, int first, int offset) {
        if (palette.length != COLORS) return new int[0];
        int[] result = palette.clone();
        int origin = first & 15;
        for (int i = 0; i < COLORS; i++) {
            int from = (origin + i) & 15;
            int to = (i + offset) & 15;
            result[to] = palette[from];
        }
        return result;
    }

    /** Keep a detached copy so an editor can undo a change. */
    public static int[] paint(int[] rows, int x, int y, int value) {
        if (rows.length != HEIGHT || x < 0 || x >= WIDTH || y < 0 || y >= HEIGHT)
            return new int[0];
        int[] edited = rows.clone();
        edited[y] = insert(rows[y], x, value);
        return edited;
    }

    /** Show the exact color that a brush will paint. */
    public static int brushPreview(int[] rows, int[] palette, int x, int y, int value) {
        if (palette.length != COLORS) return 0;
        int[] edited = paint(rows, x, y, value);
        if (edited.length == 0) return 0;
        return palette[extract(edited[y], x)];
    }

    /** Decode the two edge pixels of each row for sprite stitching. */
    public static int[] edges(int[] rows, int[] palette) {
        if (rows.length != HEIGHT || palette.length != COLORS) return new int[0];
        int[] colors = new int[2 * HEIGHT];
        for (int i = 0; i < HEIGHT; i++) {
            int bits = rows[i];
            colors[2 * i] = palette[bits & 15];
            colors[2 * i + 1] = palette[bits >>> 28];
        }
        return colors;
    }

    /** Right edge in the legacy renderer. */
    public static int legacyRight(int[] rows, int[] palette, int y) {
        if (rows.length != HEIGHT || palette.length != COLORS) return 0;
        if (y < 0 || y >= HEIGHT) return 0;
        return palette[rows[y] >> 28]; // BUG: sign extension for indices 8..15
    }

    /** Last word of a tile, as read by the old stream indexer. */
    public static int legacyLast(int[] stream, int offset) {
        if (offset < 0 || offset + HEIGHT - 1 >= stream.length) return 0;
        return stream[offset + HEIGHT - 1]; // BUG: the guard itself can wrap
    }
}
