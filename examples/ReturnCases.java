/** Uses after a call must keep the corresponding receiver/argument paths
 * alive at normal returns, even when the input has no unique heap cell. */
public class ReturnCases {
    static int number(ReturnBox p) { return p.n; }
    static int mutable(ReturnBox p) { return p.value; }
    static int relay(ReturnBox p) { return number(p); }
    static int twice(ReturnBox p) { return relay(p); }
    static int rec(ReturnBox p, int k) { return k > 0 ? rec(p, k - 1) : p.n; }

    static void copy(ReturnBox[] xs, int i) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        ReturnBox y = x.copy();
        if (i >= 0 && i < x.data.length) y.data[i] = 1;
    }

    static void scalar(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = number(x);
        if (x.n == 0) a[t] = 1;
    }

    static void nonfinal(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = mutable(x);
        if (x.value == 0) a[t] = 1;
    }

    static void wrapped(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = twice(x);
        if (x.n == 0) a[t] = 1;
    }

    static void recursive(ReturnBox[] xs, int k) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = rec(x, k);
        if (x.n == 0) a[t] = 1;
    }

    static void viaCast(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = number(x);
        Object other = x;
        if (((ReturnBox) other).n == 0) a[t] = 1;
    }

    // The handler needs a fact from an earlier, normally completed call.
    static void viaHandler(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = number(x);
        try { throw null; }
        catch (NullPointerException ex) { if (x.n == 0) a[t] = 1; }
    }

    static void nullable(ReturnBox[] xs, boolean flag, int i) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        ReturnBox y = flag ? x.copy() : null;
        if (y == null) y = x.copy();
        if (i >= 0 && i < x.data.length) y.data[i] = 1;
    }

    static int replace(ReturnBox p) {
        p = new ReturnBox(1, new int[0]);
        return p.n;
    }

    static void rebind(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = replace(x);
        if (x.n == 0) a[t] = 1;
    }

    static ReturnBox fresh(ReturnBox x) { return new ReturnBox(x.n + 1, x.data); }

    static void resultRebind(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        if (x.n != 0) return;
        x = fresh(x);
        a[x.n] = 1;
    }

    static int change(ReturnBox p, ReturnBox q) {
        int old = p.value;
        q.value = 0;
        return old;
    }

    static void aliases(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = change(x, x);
        if (x.value == 0) a[t] = 1;
    }

    static void overwritten(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        int t = mutable(x);
        x.value = 0;
        if (x.value == 0) a[t] = 1;
    }

    static void boom(ReturnBox x) { x.value = 1; throw null; }

    static void exceptional(ReturnBox[] xs) {
        if (xs.length == 0) return;
        ReturnBox x = xs[0];
        int[] a = new int[1];
        x.value = 0;
        try { boom(x); }
        catch (NullPointerException ex) { a[x.value] = 1; }
    }
}

final class ReturnBox {
    final int n;
    final int[] data;
    int value;

    ReturnBox(int n, int[] data) {
        this.n = n;
        this.data = data;
    }

    ReturnBox copy() { return new ReturnBox(n, data.clone()); }
}
