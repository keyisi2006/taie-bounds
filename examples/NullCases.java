/** Null-sensitive control flow and array clone summaries without SMT. */
public class NullCases {
    static void direct(int[] a, int i) {
        if (a == null || i < 0 || i >= a.length) return;
        int[] b = a.clone();
        b[i] = 1;
        if (b == null) a[a.length] = 2;
    }

    static void nested(String[][] a, int i) {
        if (i >= 0 && i < a.length) {
            String[][] b = a.clone();
            b[i] = null;
        }
    }

    static int[] duplicate(int[] input) { return input.clone(); }

    static void returned(int[] a, int i) {
        if (i < 0 || i >= a.length) return;
        int[] b = duplicate(a);
        if (b == null) a[a.length] = 1;
        b[i] = 2;
    }

    static void erased(int[] a) {
        if (a.length == 0) return;
        Object tmp = a.clone();
        a = new int[0];
        int[] b = (int[]) tmp;
        b[0] = 1;
    }

    static void withHeap() {
        NullBox box = new NullBox();
        box.data = new int[1];
        box.i = 0;
        int[] a = box.data.clone();
        a[box.i] = 1;
        box.data[box.i] = 2;
    }

    static void onePast(int[] a) {
        int[] b = a.clone();
        b[a.length] = 1;
    }

    static void custom() {
        NullBox box = new NullBox();
        box.data = new int[1];
        int[] b = box.clone();
        b[0] = 1;
    }

    static void overwritten(boolean flag) {
        Object tmp = new int[1].clone();
        if (flag) tmp = new int[0];
        ((int[]) tmp)[0] = 1;
    }

    static void repeated(int[] a) {
        int[] b = new int[1];
        int i = 0;
        if (a != null) {
            if (a == null) i = 1;
        } else if (null != a) i = 1;
        b[i] = 1;
    }

    static void afterRead(NullBox box) {
        int[] a = new int[1];
        box.i = 0;
        if (box == null) a[1] = 1;
    }

    static void compare(int[] a) {
        int[] b = new int[1];
        if (a == b && a == null) b[1] = 1;
        if (a != b && a == null) b[1] = 2;
    }

    static void forced() {
        int[] a = new int[1];
        int[] b = null;
        try {
            b.clone();
            a[1] = 1;
        } catch (NullPointerException expected) {
            a[0] = 1;
        }
    }

    static void priorities(int[] a) {
        int[] out = new int[1];
        if (a != null) return;
        try {
            a[-1] = 1;
            out[1] = 1;
        } catch (ArrayIndexOutOfBoundsException wrong) {
            out[1] = 2;
        } catch (NullPointerException expected) {
            out[0] = 3;
        }
    }

    static void fromCatch(int[] a) {
        int[] b = new int[1];
        try { a.clone(); }
        catch (NullPointerException e) { if (a != null) b[1] = 1; }
    }

    static void nullable(boolean flag) {
        int[] b = new int[1];
        NullBox x = flag ? new NullBox() : null;
        if (x == null) b[1] = 1;
        else b[0] = 1;
    }

    static void loop(int n) {
        int[] a = null;
        for (int i = 0; i < n; ++i) {
            if (a != null) a[1] = 1;
            a = new int[1];
        }
    }

    static void loopCall(int n) {
        int[] a = new int[1];
        NullBox b = null;
        for (int i = 0; i < n; ++i) {
            try {
                b.touch();
                a[1] = 1;
            } catch (NullPointerException e) {
                b = new NullBox();
            }
        }
    }

    static void snapshot() {
        int[] a = new int[1], b = a.clone();
        b[0] = 1;
        a[a[0]] = 2;
        a[b[0]] = 3;
    }

    static void shallow() {
        NullBox x = new NullBox();
        NullBox[] a = {x};
        NullBox[] b = a.clone();
        b[0].i = 1;
        int[] dest = new int[1];
        dest[a[0].i] = 1;
    }

    // Make the witness too large for inline array rendering. Replaying
    // it needs the sparse input read via a clone of a clone.
    static void sparse(int[] a) {
        if (a.length != 256) return;
        int[] b = a.clone().clone();
        a[200] = 0;
        if (b[200] == 7) a[256] = 1;
    }

    static void fields() {
        NullBox b = new NullBox();
        int[] a = new int[1];
        if (b.data != null) a[1] = 1;
        b.data = a.clone();
        if (b.data == null) a[1] = 1;
    }
}

class NullBox {
    int i;
    int[] data;
    public int[] clone() { return new int[0]; }
    void touch() { i = 0; }
}
