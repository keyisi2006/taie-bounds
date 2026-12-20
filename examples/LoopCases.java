/** Widen loop-carried changes without discarding facts from an enclosing loop. */
public class LoopCases {
    // The write must still know the upper bound after the inner loop exits.
    static int[] encode(int[] pixels) {
        if (pixels.length != 32) return new int[0];
        int[] rows = new int[4];
        for (int y = 0; y < 4; y++) {
            int sum = 0;
            for (int x = 0; x < 8; x++) sum += pixels[8 * y + x];
            rows[y] = sum;
        }
        return rows;
    }

    // Losing the upper bound in the inner loop makes y++ appear to wrap.
    // The next read would then lose its lower bound even before that loop.
    static int[] expand(int[] rows) {
        if (rows.length != 4) return new int[0];
        int[] pixels = new int[32];
        for (int y = 0; y < 4; y++) {
            int value = rows[y];
            for (int x = 0; x < 8; x++) pixels[8 * y + x] = value;
        }
        return pixels;
    }

    // Both continue and the fall-through path can feed the loop header.
    static void skip(int[] data, boolean skipEven) {
        int i = 0;
        while (i < data.length) {
            if (skipEven && (i & 1) == 0) {
                i++;
                continue;
            }
            data[i] = i;
            i++;
        }
    }

    // Loops reached solely from a handler are absent from the normal CFG's
    // reverse postorder. Unrolling up to the array length cannot be required.
    static void recovery(int[] a, int divisor) {
        try {
            int unused = 1 / divisor;
        } catch (ArithmeticException ex) {
            for (int i = 0; i < a.length; i++) a[i] = -1;
        }
    }

    // The fourth incoming y is unsafe. Keeping the old outer bound is unsound.
    static void tooShort() {
        int[] a = new int[3];
        for (int y = 0; y < 4; y++) {
            int value = 0;
            for (int x = 0; x < 8; x++) value += x;
            a[y] = value;
        }
    }

    // An inner loop is allowed to change the outer counter.
    static void drift() {
        int[] a = new int[4];
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) y++;
            a[y] = 1;
        }
    }
}
