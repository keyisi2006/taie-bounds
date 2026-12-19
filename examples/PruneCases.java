/** Precision checks for call slicing and live DBM coordinates. */
public class PruneCases {
    static native int unknown(int n);
    static native boolean available();
    static native void consume(int[] a);
    static native void consumeMatrix(int[][] a);

    // A successful allocation establishes n >= 1 even though the array dies at the call.
    public static void lengthGuard(int[] a, int n) {
        if (n < 0) return;
        int length = n - 1;
        consume(new int[length]);
        if (n <= a.length) a[n - 1] = 1;
    }

    public static void multiLengthGuard(int[] a, int n) {
        if (n < 0) return;
        int length = n - 1;
        consumeMatrix(new int[length][2]);
        if (n <= a.length) a[n - 1] = 1;
    }

    public static void multipleUses(int[] data) {
        int i = unknown(0);
        if (i >= 0 && i < data.length) data[i] = 0;
    }

    public static void repeatedTest(int[] a) {
        int value = unknown(0);
        if (value >= 0 && value < 0) a[a.length] = 1;
    }

    public static void singleUse(int[] data) {
        if (available() && data.length > 0) data[0] = 1;
    }

    public static void opaqueArgs(int[] data) {
        int offset = data.length - 1;
        int value = unknown(offset);
        if (data.length > 0) data[0] = 1;
    }

    // Integer division/remainder must still stop normal flow when n == 0.
    public static void division(int[] a, int n) {
        if (n != 0) return;
        unknown(42 / n);
        a[a.length] = 1;
    }

    public static void remainder(int[] a, int n) {
        if (n != 0) return;
        unknown(42 % n);
        a[a.length] = 1;
    }

    // t is dead after the multiplication, but 2*t still witnesses that i is even.
    public static void parity(int[] a) {
        int t = a.length - 1;
        if (t < 0 || t > 10) return;
        int i = 2 * t;
        int index = 0;
        if (i == 3) index = a.length;
        a[index] = 1;
    }

    public static void evenBranch(int[] a) {
        int t = a.length - 1;
        if (t < 0 || t > 10) return;
        int i = 2 * t;
        int index = 0;
        if (i == 4) index = a.length;
        a[index] = 1; // reachable out-of-bounds write for length 3
    }

    private static int pos;

    public static void sideEffect() {
        int[] a = new int[1];
        pos = 0;
        if (available()) a[pos] = 1; // available() may have overwritten pos.
    }

    // An external receiver can dispatch to both PruneReader.write and an unknown override.
    public static void mixed(PruneReader reader) {
        int[] a = new int[4];
        int i = a.length - 1;
        reader.write(a, i);
    }
}

class PruneReader {
    void write(int[] a, int i) { a[i] = 1; }
}
