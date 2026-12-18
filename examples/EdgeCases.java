/** Regression cases beyond the initial 25 methods. No framework helpers needed. */
public class EdgeCases {
    public static int alias(int[] a, int i) {
        int[] b = a;
        if (i >= 0 && i < a.length) return b[i];
        return 0;
    }

    public static void rebind(int[] a, int[] b, int i) {
        int n = a.length;
        a = b;
        if (i >= 0 && i < n) a[i] = 1;
    }

    public static void allocate(int count) {
        int[] a = new int[count];
        for (int i = 0; i < count; i++) a[i] = i;
    }

    public static void constants() {
        int[] a = new int[4];
        a[3] = 1;
        a[4] = 1;
    }

    public static int dead(int[] a, int i) {
        if (i < 0 && i >= 0) return a[i];
        return 0;
    }

    public static void nested(int[] a, int[] b) {
        for (int i = 0; i < a.length; i++) {
            for (int j = 0; j < b.length; j++) a[i] = b[j];
        }
    }

    public static int readOld(int[] a, int i) {
        if (i >= 0 && i < a.length) {
            i = a[i];
            return a[i];
        }
        return 0;
    }

    public static void staleLength(int[] a, int[] b, boolean change) {
        if (a.length < 1) return;
        if (change) a = b;
        a[0] = 1;
    }

    public static void wrap(int[] a, int i) {
        if (i >= 0 && i < a.length) {
            i *= 2;
            if (i < a.length) a[i] = 1;
        }
    }

    public static void sign(int[] a, int i) {
        if (i < 0) {
            int j = -i;
            if (j < a.length) a[j] = 1;
        }
    }

    public static int staleDivision(int[] a) {
        int n = a.length;
        int t = n / 2;
        n = 0;
        if (0 < t) return a[n + a.length];
        return 0;
    }

    public static int selected(int[] a, int i) {
        if (a.length < 2) return 0;
        switch (i) {
            case 1: return a[i];
            case -1: return a[i];
            default: return 0;
        }
    }

    public static int handler(int[] a) {
        try {
            if (a.length == 0) throw new IllegalArgumentException();
            return a[0];
        } catch (IllegalArgumentException e) {
            return a[0];
        }
    }

    private static int arbitrary() { return -1; }

    public static void unknownCall(int[] a) {
        int i = arbitrary();
        a[i] = 1;
    }

    public int instance(int[] a, int i) {
        if (i >= 0 && i < a.length) return a[i];
        return 0;
    }

    public static void indexAfterLoop(int[] a, int k) {
        int i = 0;
        while (i < a.length && i < k) i++;
        if (i < a.length) a[i] = 1;
    }
}
