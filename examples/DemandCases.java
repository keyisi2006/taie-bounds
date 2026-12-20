/** Interprocedural heap demand and projections at merged entries. */
public class DemandCases {
    // At K=0, left and right each need only one allocation's field.
    // Both have to supply p.i at the shared entry to relay.
    static void read(DemandBox p) {
        int[] a = new int[1];
        a[p.i] = 1;
    }

    static void relay(DemandBox p) { read(p); }

    static void left(DemandBox x) {
        // This access exposes the size of the caller's layout in the report.
        int[] marker = new int[1];
        marker[0] = 0;
        relay(x);
    }

    static void right(DemandBox y) { relay(y); }

    static void start() {
        DemandBox x = new DemandBox(), y = new DemandBox();
        left(x);
        right(y);
    }

    // At K=0 the recursive call adds y as another origin of the same demand.
    static void swap(DemandCell x, DemandCell y, int depth) {
        if (depth > 0) swap(y, x, depth - 1);
        else {
            int[] dest = new int[1];
            dest[x.index] = 1;
        }
    }

    static void recursive() {
        DemandCell x = new DemandCell(), y = new DemandCell();
        y.index = 1;
        swap(x, y, 1);
    }

    // The modified object is reached indirectly, and the write must survive unwinding.
    static void fail(DemandCell p) {
        p.next.index = 1;
        throw null;
    }

    static void indirect() {
        DemandCell x = new DemandCell(), y = new DemandCell();
        x.next = y;
        int[] dest = new int[1];
        try { fail(x); }
        catch (NullPointerException expected) { dest[y.index] = 1; }
    }
}

class DemandBox {
    final int i;
    DemandBox() { i = 0; }
}

class DemandCell {
    int index;
    DemandCell next;
}
