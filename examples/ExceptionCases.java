/** Exceptional transfers in both abstract stages. No SMT required. */
public class ExceptionCases {
    static int divide(int n) { return 8 / n; }

    static void beforeAssignment(int n) {
        int[] a = new int[1];
        int x = 0;
        try {
            x = divide(n);
        } catch (ArithmeticException e) {
            a[x] = 0;
            a[n] = 1;
        }
    }

    static void negative(int n) {
        int[] dst = new int[1];
        try {
            dst = new int[n];
        } catch (NegativeArraySizeException e) {
            if (n >= 0) dst[1] = 1;
            dst[0] = 2;
        }
    }

    static void bounds(int index) {
        int[] a = new int[1];
        if (index < 0) return;
        try {
            a[index] = 1;
        } catch (ArrayIndexOutOfBoundsException e) {
            if (index < 1) a[1] = 1;
            a[0] = 2;
        }
    }

    static void ordered() {
        int[] a = new int[1];
        try {
            divide(0);
            a[2] = 0;
        } catch (ArithmeticException e) {
            a[0] = 0;
        } catch (RuntimeException other) {
            a[1] = 0;
        }
    }

    static void writeThenThrow(ExBox box, boolean fail) {
        box.i = 0;
        if (fail) throw null;
        box.i = 1;
    }
    static void relay(ExBox b, boolean fail) { writeThenThrow(b, fail); }
    static void split(boolean fail) {
        ExBox b = new ExBox(1);
        b.i = 9;
        try {
            relay(b, fail);
            b.data[b.i] = 1;
        } catch (NullPointerException e) {
            b.data[b.i] = 1;
        }
    }

    static void replace(ExHolder h) {
        h.ref = new ExBox(1);
        throw null;
    }
    static void viaField() {
        ExHolder h = new ExHolder();
        h.ref = new ExBox(0);
        try { replace(h); }
        catch (NullPointerException e) {
            h.ref.data[0] = 1;
            h.ref.data[1] = 2;
        }
    }

    static void unsafeWrite(ExBox b) {
        b.i = 1;
        throw null;
    }
    static void bad() {
        ExBox b = new ExBox(1);
        try { unsafeWrite(b); }
        catch (RuntimeException e) { b.data[b.i] = 1; }
    }

    static ExBox make(int n) { return new ExBox(n); }
    static ExBox saved;
    static void hidden() {
        try {
            saved = make(1);
            throw null;
        } catch (NullPointerException ignored) {}
    }

    static void generations() {
        ExBox old = make(0);
        hidden();
        saved.data[0] = 1;
        old.data[0] = 2;
    }

    static void fresh(boolean fail) {
        try { if (fail) throw null; }
        catch (RuntimeException ignored) {}
        ExBox x = new ExBox(1);
        x.data[0] = 1;
    }

    static void cleanup(ExBox b) {
        try { throw null; }
        finally { b.i = 0; }
    }
    static void finallyWrite() {
        ExBox b = new ExBox(1);
        b.i = 1;
        try { cleanup(b); }
        catch (RuntimeException e) { b.data[b.i] = 1; }
    }

    static void safeStore() {
        int[] a = new int[1];
        try { a[0] = 0; }
        catch (RuntimeException e) { a[1] = 1; }
    }

    static void rethrow(IllegalArgumentException problem) {
        try { throw problem; }
        catch (IllegalArgumentException caught) { throw caught; }
    }
    static void typed() {
        IllegalArgumentException problem = new IllegalArgumentException();
        int[] a = new int[1];
        try { rethrow(problem); }
        catch (NullPointerException e) { a[2] = 1; }
        catch (IllegalArgumentException e) { a[0] = 1; }
    }

    static void updateUnknown(ExBox b) {
        b.i = 0;
        throw null;
    }
    static void unknown(ExBox[] boxes) {
        if (boxes.length == 0) return;
        ExBox b = boxes[0];
        b.i = 1;
        int[] a = new int[1];
        try { updateUnknown(b); }
        catch (NullPointerException e) { a[b.i] = 1; }
    }

    static int[] failedResult(ExBox b) {
        b.i = 0;
        throw null;
    }

    static void keepTarget() {
        int[] a = new int[1];
        ExBox b = new ExBox(0);
        b.i = 1;
        try { a = failedResult(b); }
        catch (RuntimeException e) { a[b.i] = 1; }
    }

    static void recursive(int depth, ExBox b) {
        if (depth > 0) recursive(depth - 1, b);
        else {
            b.i = 1;
            throw null;
        }
    }

    static void throughRecursion() {
        ExBox b = new ExBox(1);
        try { recursive(6, b); }
        catch (RuntimeException ex) { b.data[b.i] = 1; }
    }

    static void retry(int n) {
        int[] a = new int[1];
        for (int i = 0; i < n; i++) {
            try { divide(i); }
            catch (ArithmeticException e) { a[i] = 1; }
        }
    }
}
class ExBox {
    int i;
    int[] data;
    ExBox(int n) { data = new int[n]; }
}
class ExHolder { ExBox ref; }
