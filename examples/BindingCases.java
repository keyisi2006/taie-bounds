/** Low-K edge projections. Each bad store is exercised by BindingRegression. */
public class BindingCases {
    // These two call sites merge at K=0. Each object individually satisfies i < data.length.
    static void write(BindingBox p) { p.data[p.i] = 1; }
    static void small() {
        BindingBox a = new BindingBox();
        a.data = new int[1];
        write(a);
    }
    static void large() {
        BindingBox b = new BindingBox();
        b.data = new int[5];
        b.i = 4;
        write(b);
    }

    // At K=1, relay has two clones but use has one. Each entering edge is exact.
    static void use(BindingBox p) { p.data[p.i] = 2; }
    static void relay(BindingBox p) { use(p); }
    static void first() {
        BindingBox a = new BindingBox();
        a.data = new int[1];
        relay(a);
    }
    static void last() {
        BindingBox b = new BindingBox();
        b.data = new int[5];
        b.i = 4;
        relay(b);
    }

    // A non-leaf cannot coalesce heap cells. Export the updated path to
    // the right heap object so it survives an intervening reference field.
    static int id(int n) { return n; }
    static void resize(BindingBox b, int n) { b.data = new int[id(n)]; }
    static BindingBox saved;
    static void publishSmall() {
        BindingBox a = new BindingBox();
        resize(a, 2);
        saved = a;
        saved.data[1] = 1;
    }
    static void publishLarge() {
        BindingBox a = new BindingBox();
        resize(a, 4);
        saved = a;
        saved.data[3] = 1;
    }

    // Unknown receiver provenance. Only the path of the returned reference
    // can carry the length, and each return has a different local.
    static BindingBox choose(BindingBox[] cells, boolean flag) {
        if (flag) {
            BindingBox x = cells[0];
            x.data = new int[1];
            return x;
        }
        BindingBox y = cells[1];
        y.data = new int[2];
        return y;
    }
    static void fromResult(BindingBox[] cells, boolean flag) {
        if (cells.length < 2) return;
        BindingBox x = choose(cells, flag);
        x.data[0] = 1;
        x.data[1] = 1;
    }

    // Both paths survive a reference return, including the factor 2 on i.
    static BindingBox pair(BindingBox[] cells, int n) {
        BindingBox b = cells[0];
        b.data = new int[2 * (n + 1)];
        b.i = n;
        return b;
    }
    static void scaled(BindingBox[] cells, int n) {
        if (cells.length == 0 || n < 0 || n > 1000) return;
        BindingBox b = pair(cells, n);
        b.data[2 * b.i + 1] = 1;
    }

    // Distinct formal parameters using the same field need separate slots.
    static void two(BindingBox a, BindingBox b) { a.i = 1; b.i = 0; }
    static void left() {
        BindingBox x = new BindingBox(), y = new BindingBox();
        two(x, y);
        int[] dst = new int[1];
        dst[y.i] = 1;
        dst[x.i] = 1;
    }
    static void right() { two(new BindingBox(), new BindingBox()); }

    static void maybeSet(BindingBox b) { if (b != null) b.i = 0; }
    static void nullable(boolean flag) {
        BindingBox x = new BindingBox();
        x.i = 1;
        maybeSet(flag ? x : null);
        int[] dst = new int[1];
        dst[x.i] = 1;
    }

    // A choice of two receivers cannot assume both arrays have length 2.
    static void mixed(boolean flag) {
        BindingBox a = new BindingBox(), b = new BindingBox();
        a.data = new int[2];
        b.data = new int[1];
        writeSecond(flag ? a : b);
    }
    static void writeSecond(BindingBox b) { b.data[1] = 1; }

    // All edges have singleton actuals, but aliasing differs between edges.
    static void interfere(BindingBox a, BindingBox b) {
        a.i = 0;
        b.i = 1;
        int[] dst = new int[1];
        dst[a.i] = 1;
    }
    static void aliases(boolean flag) {
        BindingBox a = new BindingBox();
        BindingBox b = new BindingBox();
        if (flag) interfere(a, a);
        else interfere(b, a);
    }

    static BindingBox make() { return new BindingBox(); }
    static BindingBox recycle(BindingBox old) {
        BindingBox next = make();
        next.i = 1;
        old.i = 0;
        return next;
    }
    static void generation() {
        BindingBox x = make();
        BindingBox y = recycle(x);
        int[] dst = new int[1];
        dst[y.i] = 1;
    }

    static void change(BindingBox x, BindingBox y) {
        x.i = 1;
        x = y;
        x.i = 0;
    }
    static void reassigned() {
        BindingBox a = new BindingBox();
        change(a, new BindingBox());
        int[] dst = new int[1];
        dst[a.i] = 1;
    }

    static BindingBox fresh(BindingBox x) {
        x.i = 0;
        BindingBox y = new BindingBox();
        y.i = 1;
        return y;
    }
    static void overwritten() {
        BindingBox a = new BindingBox();
        a = fresh(a);
        int[] dst = new int[1];
        dst[a.i] = 1;
    }
}

class BindingBox {
    int i;
    int[] data;
}
