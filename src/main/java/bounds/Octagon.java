package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.language.type.ArrayType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static bounds.Dimensions.*;

/**
 * A coherent matrix: d[i,j] bounds signed(i) - signed(j), bar(i) = i ^ 1.
 * Facts stored in the solver are never mutated. A null fact represents bottom.
 */
final class Octagon {
    private static final long INF = Long.MAX_VALUE / 4;
    private final Dimensions space;
    private final int n;
    private final long[] d;

    record Range(long low, long high) {
        static final Range INT = new Range(Integer.MIN_VALUE, Integer.MAX_VALUE);
        static final Range LENGTH = new Range(0, Integer.MAX_VALUE);

        boolean fits() { return low >= Integer.MIN_VALUE && high <= Integer.MAX_VALUE; }
        boolean singleton() { return low == high; }
        Range plus(long c) { return new Range(low + c, high + c); }
        Range times(long k) {
            return k >= 0 ? new Range(low * k, high * k) : new Range(high * k, low * k);
        }
    }

    private Octagon(Dimensions space, long[] d) {
        this.space = space;
        this.n = 2 * space.dims.size();
        this.d = d;
    }

    static Octagon top(Dimensions space) {
        int n = 2 * space.dims.size();
        Octagon a = new Octagon(space, new long[n * n]);
        Arrays.fill(a.d, INF);
        for (int i = 0; i < n; i++) a.d[i * n + i] = 0;
        return a.close();
    }

    Octagon copy() { return new Octagon(space, d.clone()); }

    boolean same(Octagon other) { return other != null && Arrays.equals(d, other.d); }

    long bound(int i, int j) { return d[i * n + j]; }

    private boolean constrain(int i, int j, long c) {
        if (c >= bound(i, j)) return false;
        d[i * n + j] = d[(j ^ 1) * n + (i ^ 1)] = c;
        return true;
    }

    private void restrict(int i, Range r) {
        constrain(i, i ^ 1, 2 * r.high);
        constrain(i ^ 1, i, -2 * r.low);
    }

    private static Range type(Var v) {
        return v.getType() instanceof ArrayType ? Range.LENGTH : Range.INT;
    }

    Range range(Var v) {
        Integer c = constant(v);
        if (c != null) return new Range(c, c);
        int i = space.node(v);
        return i < 0 ? type(v) : new Range(-bound(i ^ 1, i) / 2, bound(i, i ^ 1) / 2);
    }

    /** Upper bound on a - b, or a + b when sum is set. */
    long upper(Var a, Var b, boolean sum) {
        int i = space.node(a), j = space.node(b);
        if (i >= 0 && j >= 0) return bound(i, sum ? j ^ 1 : j);
        return range(a).high + (sum ? range(b).high : -range(b).low);
    }

    Range binary(Var a, Var b, boolean sum) {
        long low = -upper(b, a, false);
        if (sum) {
            int i = space.node(a), j = space.node(b);
            low = i >= 0 && j >= 0 ? -bound(i ^ 1, j) : range(a).low + range(b).low;
        }
        return new Range(low, upper(a, b, sum));
    }

    // Called on a private copy. Every coordinate has a finite type bound before Floyd.
    Octagon close() {
        for (int i = 0; i < n; i += 2) {
            Dim x = space.dim(i);
            restrict(i, type(x.var()).times(x.factor()));
        }
        if (!tighten()) return null;
        if (space.mode == Mode.INTERVAL) {
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) {
                if (i != j) d[i * n + j] = bound(i, i ^ 1) / 2 + bound(j ^ 1, j) / 2;
            }
        }
        // The cap affects precision only. Each step is a valid implication.
        for (int round = 0; round < 2 && reduce(); round++) {
            if (!tighten()) return null;
        }
        return this;
    }

    private boolean tighten() {
        for (int k = 0; k < n; k++) {
            int row = k * n;
            for (int i = 0; i < n; i++) {
                long ik = bound(i, k);
                if (ik == INF) continue;
                int base = i * n;
                for (int j = 0; j < n; j++) {
                    if (d[row + j] != INF) d[base + j] = Math.min(d[base + j], ik + d[row + j]);
                }
                if (d[base + i] < 0) return false;
            }
        }
        long[] u = new long[n];
        for (int i = 0; i < n; i++) u[i] = Math.floorDiv(bound(i, i ^ 1), 2L);
        for (int i = 0; i < n; i++) {
            if (u[i] + u[i ^ 1] < 0) return false;
            for (int j = 0; j < n; j++) constrain(i, j, u[i] + u[j ^ 1]);
        }
        return true;
    }

    private boolean reduce() {
        boolean changed = false;
        for (List<Cell> group : space.groups) {
            long best = INF;
            for (Cell c : group) best = Math.min(best, Math.floorDiv(bound(c.row(), c.col()), c.factor()));
            for (Cell c : group) changed |= constrain(c.row(), c.col(), best * c.factor());
        }
        return changed;
    }

    /** Add k*x - y <= c. Constant and omitted coordinates use their interval bounds. */
    boolean assume(Var x, int k, Var y, long c) {
        int i = space.node(x, k), j = space.node(y);
        Range a = range(x).times(k), b = range(y);
        if (a.low - b.high > c) return false;
        if (i >= 0 && j >= 0) constrain(i, j, c);
        else if (i >= 0) constrain(i, i ^ 1, 2 * (b.high + c));
        else if (j >= 0) constrain(j ^ 1, j, 2 * (c - a.low));
        return true;
    }

    /** Only the normal successor knows that this particular access succeeded.
     * The access itself is always checked against its unrefined incoming fact. */
    Octagon afterAccess(Var index, Var array) {
        Range r = range(index);
        if (r.high < 0) return null;
        if (r.low >= 0 && upper(index, array, false) < 0) return this;
        Octagon out = copy();
        int i = space.node(index);
        if (i >= 0) out.constrain(i ^ 1, i, 0);
        return out.assume(index, 1, array, -1) ? out.close() : null;
    }

    Octagon restrictTo(Var x, Range r) {
        Range old = range(x);
        if (old.low > r.high || r.low > old.high) return null;
        int i = space.node(x);
        if (i < 0) return this;
        Octagon out = copy();
        out.restrict(i, r);
        return out.close();
    }

    Octagon forget(Var x) { return assign(x, type(x)); }

    Octagon assign(Var x, Range r) { return assign(x, r, null, 0, 0); }

    /** x := k*y + c, with interval r evaluated in the pre-state. */
    Octagon assign(Var x, Range r, Var y, long k, long c) {
        if (space.node(x) < 0) return this;
        if (!r.fits()) return forget(x);
        Octagon out = copy();
        if (x == y && k == 1) {
            if (c == 0) return this;
            // Translate every signed copy simultaneously, including the scaled coordinates.
            long[] off = new long[n];
            for (int i = 0; i < n; i++) if (space.dim(i).var() == x) off[i] = space.coefficient(i) * c;
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                out.d[i * n + j] += off[i] - off[j];
            return out.close();
        }
        for (int i = 0; i < n; i++) if (space.dim(i).var() == x) {
            for (int j = 0; j < n; j++) if (i != j) out.d[i * n + j] = out.d[j * n + i] = INF;
        }
        for (int i = 0; i < n; i += 2) if (space.dim(i).var() == x) {
            int f = space.coefficient(i);
            out.restrict(i, r.times(f));
            if (y == null || Math.abs(k) * f > MAX_FACTOR) continue;
            int j = space.node(y, (int) Math.abs(k) * f);
            if (j < 0) continue;
            if (k < 0) j ^= 1;
            // Preserve implications through the old value even for x := -x.
            for (int t = 0; t < n; t++) if (space.dim(t).var() != x) {
                out.constrain(i, t, bound(j, t) + f * c);
                out.constrain(t, i, bound(t, j) - f * c);
            }
        }
        return out.close();
    }

    /** Simultaneously rename a projection of source into this fact and intersect.
     * Bindings need not be one-to-one (aliased or repeated actuals, identity returns).
     * No Var index is ever interpreted in the other method's coordinate space.
     */
    record Binding(Var from, Var to) {}
    private record Coordinate(int from, int to) {}

    Octagon importFacts(Octagon source, List<Binding> bindings) {
        // Constants have no DBM coordinates. Specialize a shared exit to this call's
        // literal arguments before using any of its return bounds.
        for (Binding b : bindings) {
            Integer literal = constant(b.to);
            if (literal != null) {
                source = source.restrictTo(b.from, new Range(literal, literal));
                if (source == null) return null;
            }
        }
        Octagon out = copy();
        List<Coordinate> coords = new ArrayList<>();
        for (Binding b : bindings) {
            if (space.node(b.to) < 0) continue;
            Range range = source.range(b.from);
            for (int i = 0; i < n; i += 2) {
                if (space.dim(i).var() != b.to) continue;
                int factor = space.coefficient(i);
                out.restrict(i, range.times(factor));
                int from = source.space.node(b.from, factor);
                if (from >= 0) {
                    coords.add(new Coordinate(from, i));
                    coords.add(new Coordinate(from ^ 1, i ^ 1));
                }
            }
        }
        for (Coordinate a : coords) {
            for (Coordinate b : coords)
                out.constrain(a.to, b.to, source.bound(a.from, b.from));
        }
        return out.close();
    }

    Octagon join(Octagon rhs) {
        if (rhs == null || this == rhs) return this;
        Octagon result = null;
        for (int i = 0; i < d.length; i++) if (d[i] < rhs.d[i]) {
            if (result == null) result = copy();
            result.d[i] = rhs.d[i];
        }
        return result == null ? this : result;
    }

    Octagon widen(Octagon next) {
        Octagon raw = copy();
        for (int i = 0; i < d.length; i++) if (d[i] < next.d[i]) raw.d[i] = INF;
        return raw;
    }

    Octagon intersect(Octagon other) {
        Octagon out = copy();
        for (int i = 0; i < d.length; i++) out.d[i] = Math.min(d[i], other.d[i]);
        return out.close();
    }
}
