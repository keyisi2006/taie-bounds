/** Constant division, including Java's signed remainder and overflow corner cases. */
public class DivisionCases {
    static void viaLength(int[] a) {
        int[] dst = new int[a.length / 3];
        for (int i = 0; i < dst.length; ++i) dst[i] = a[3 * i + 2];
    }

    static void delayed(int[] a, int i) {
        int q = (a.length - 1) / 2;
        if (i < 1) return;
        if (i <= q) a[2 * i] = 1;
    }

    static int positive(int[] a, int n) {
        if (a.length < 3 || n < 0) return 0;
        int q = n / 3;
        return a[n - 3 * q];
    }

    static int negative(int[] a, int n) {
        if (a.length < 3 || n > 0) return 0;
        int q = n / 3;
        return a[3 * q - n];
    }

    static int bothSigns(int[] a, int n) {
        if (a.length < 5) return 0;
        int q = n / 3;
        return a[n - 3 * q + 2];
    }

    static int negativeDivisor(int[] a, int n) {
        if (a.length < 3 || n < 0) return 0;
        int q = n / -3;
        return a[n + 3 * q];
    }

    static int negativeQuotient(int[] a, int n) {
        int q = n / 3;
        if (q < 0 && a.length >= 3) return a[3 * q - n];
        return 0;
    }

    static void inPlace(int[] a) {
        int q = a.length;
        q /= 3;
        if (q > 0) a[3 * q - 1] = 1;
    }

    static int minDivisor(int[] a, int n) {
        if (a.length < 2) return 0;
        return a[n / Integer.MIN_VALUE];
    }

    static int zeroDivisor(int[] a, int k) {
        if (k != 0) return 0;
        return a[1 / k];
    }

    // The following accesses all have concrete out-of-bounds witnesses.
    static void zeroQuotient(int[] a) {
        int q = (a.length - 1) / 2;
        if (q >= 0) a[0] = 1;
    }

    static void overwrite(int[] a, int n) {
        int q = n / 3;
        ++q;
        if (q > 0 && n < 0) a[a.length] = 1;
    }

    static void overwriteDividend(int[] a, int n) {
        int q = n / 3;
        n -= 4;
        if (q > 0 && n < 0) a[a.length] = 1;
    }

    static void merged(int[] a, int n, boolean b) {
        int q = b ? n / 3 : 1;
        if (q > 0 && n < 0) a[a.length] = 1;
    }

    static void wrap(int[] a, int n) {
        if (n == Integer.MIN_VALUE) a[n / -1] = 1;
    }
}
