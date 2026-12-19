/** Focused symbolic-execution examples, verified with solver reports and JVM replay. */
public class SmtCases {
    public static int signed(int x) {
        int[] a = new int[2];
        if (x / 3 == -2 && x % 3 == -1) return a[x]; // x == -7
        return 0;
    }

    public static int minDiv(int x, int d) {
        int[] a = new int[1];
        if (x < 0 && d == -1 && x / d < 0) return a[x / d];
        return 0;
    }

    public static int shift(int x, int bits) {
        int[] a = new int[1];
        if (bits == 63 && (x >> bits) == -1 && (x << (bits + 1)) == x)
            return a[x >>> bits]; // low five bits of the distance
        return 0;
    }

    public static int narrow(int x) {
        int[] a = new int[2];
        if ((char) x == 65535 && (short) x == -1) return a[(byte) x];
        return 0;
    }

    public static int alias(int[] a, int[] b) {
        if (a == b && a.length == 1) {
            a[0] = -1;
            return b[b[0]];
        }
        return 0;
    }

    public static int original(int[] a) {
        if (a.length != 1 || a[0] != 5) return 0;
        a[0] += 1;
        return a[a[0]]; // the witness must show 5 in the initial array
    }

    public static int sparse(int[] a) {
        if (a.length == 1000000 && a[999999] == -77) return a[a[999999]];
        return 0;
    }

    public static int zeroes(int i) {
        int[] a = new int[2];
        a[i & 1] = 1;
        return a[a[(i ^ 1) & 1]]; // an untouched element has value zero
    }

    public static int earlier(int x) {
        int[] a = new int[1];
        int t = a[x & 1];
        return a[x & 1] + t; // if this executes, the identical first access succeeded
    }

    public static int divisor(int x) {
        int[] a = new int[1];
        int q = 17 / x;
        return a[x == 0 ? 1 : 0] + q;
    }

    public static int allocation(int n) {
        int[] a = new int[n];
        int[] b = new int[1];
        return b[n < 0 ? 1 : 0] + a.length;
    }

    public static int nullBase(int[] a) {
        if (a != null) return 0;
        return a[-1]; // NullPointerException takes priority over bad index
    }

    public static void loop() {
        int[] a = new int[1];
        for (int i = 0; i < 5; ++i) a[i == 4 ? 1 : 0] = i;
    }

    public static void bounded(int x) {
        int[] a = new int[2];
        for (int i = 0; i < 3; ++i) a[(x + i) & 1] = i;
    }

    public static void recursion() { descend(4); }
    private static void descend(int n) {
        if (n > 0) descend(n - 1);
        else {
            int[] a = new int[0];
            a[0] = 7;
        }
    }

    public static int caught(int x) {
        int[] a = new int[0];
        try {
            return divide(x);
        } catch (ArithmeticException e) {
            return a[x];
        }
    }
    private static int divide(int x) { return 1 / x; }

    static native int opaque();
    public static int unsupported() {
        int[] a = new int[1];
        return a[opaque()];
    }

    public static byte byteArray(byte[] a) {
        if (a.length == 2 && a[0] < 0) return a[a[0]];
        return 0;
    }

    public static long longBounds(long[] a) {
        if (a.length == 1) return a[1];
        return 0;
    }
}
