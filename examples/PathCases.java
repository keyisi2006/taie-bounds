/** Access paths on unknown, multiple and summarized receivers. */
public class PathCases {
    // Array elements have unknown object identity in stage 1.
    static void unknown(PathCell[] cells) {
        if (cells.length == 0) return;
        PathCell p = cells[0];
        p.buf = new int[2];
        p.i = 1;
        p.buf[p.i] = 1;
    }

    static void merged(boolean flag, PathCell a, PathCell b) {
        PathCell p = flag ? a : b;
        int[] dst = new int[p.n];
        for (int i = 0; i < p.n; i++) dst[i] = 1;
    }

    static PathCell make(int n) { return new PathCell(n); }

    static void older(int n) {
        if (n < 1) return;
        PathCell old = make(n);
        make(1);
        for (int i = 0; i < old.data.length; i++) old.data[i] = 0;
    }

    static void alias(PathCell[] cells) {
        if (cells.length < 2) return;
        PathCell a = cells[0], b = cells[1];
        a.i = 0;
        b.i = 1;
        int[] dst = new int[1];
        dst[a.i] = 1;
    }

    static void replaced(PathCell[] cells) {
        if (cells.length < 2) return;
        PathCell p = cells[0];
        int[] dst = new int[p.n];
        p = cells[1];
        if (p.n > 0) dst[p.n - 1] = 1;
    }

    static void set(PathCell p, int i) { p.i = i; }
    static int read(PathCell p) { return p.i; }

    static void across(PathCell[] cells) {
        if (cells.length == 0) return;
        PathCell p = cells[0];
        set(p, 0);
        int[] dst = new int[1];
        dst[read(p)] = 1;
        set(p, 1);
        dst[p.i] = 1;
    }

    static void updateAlias(PathCell[] cells) {
        if (cells.length < 2) return;
        PathCell a = cells[0], b = cells[1];
        a.i = 0;
        set(b, 1);
        int[] dst = new int[1];
        dst[a.i] = 1;
    }

    static void reassign(PathCell p, PathCell other) {
        p.i = 1;
        p = other;
        p.i = 0;
    }

    static void reassignCaller(PathCell[] cells) {
        if (cells.length < 2) return;
        PathCell a = cells[0];
        reassign(a, cells[1]);
        int[] dst = new int[1];
        dst[a.i] = 1;
    }

    static void copy(PathCell[] cells) {
        if (cells.length == 0) return;
        PathCell a = cells[0];
        a.i = 0;
        Object ref = a;
        PathCell b = (PathCell) ref;
        int[] dst = new int[1];
        dst[b.i] = 1;
        b.i++;
        dst[a.i] = 1;
    }

    // Both calls pass a reference of unknown provenance. Only the second
    // caller can supply a fact about the final field before its first read.
    static void unobserved(PathCell[] cells) {
        if (cells.length > 0) lateRead(cells[0]);
    }

    static void observed(PathCell[] cells) {
        if (cells.length == 0) return;
        PathCell p = cells[0];
        if (p.n == 0) lateRead(p);
    }

    static void lateRead(PathCell p) {
        int[] dst = new int[1];
        dst[0] = 1;
        dst[p.n] = 2;
    }

    static native void mutate(PathCell p);

    static void opaque(PathCell[] cells) {
        if (cells.length == 0) return;
        PathCell p = cells[0];
        p.i = 0;
        int[] dst = new int[p.n];
        mutate(p);
        if (p.n > 0) dst[p.n - 1] = 1;
        dst[p.i] = 2;
    }
}

class PathCell {
    final int n;
    final int[] data;
    int i;
    int[] buf;
    PathCell(int n) { this.n = n; data = new int[n]; }
}
