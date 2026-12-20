package bounds;

import bounds.Layout.Cell;
import pascal.taie.ir.exp.Var;
import pascal.taie.language.type.ArrayType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static bounds.Dimensions.*;

/**
 * A coherent matrix: d[i,j] bounds signed(i) - signed(j), bar(i) = i ^ 1.
 * Facts stored in the solver are never mutated. A null fact represents bottom.
 */
final class Octagon {
    private static final long INF = Long.MAX_VALUE / 4;
    final Layout space;
    private final int n;
    private final long[] d;
    // Some normal path may have changed fields not named in this method.
    private boolean opaqueWrites;
    // Must facts for Java's conditional remainder bounds. Only local integer
    // operands are tracked. Share the set until an assignment or join changes it.
    private Set<Quotient> quotients = Set.of();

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

    private Octagon(Layout space, int n, long[] d, boolean opaqueWrites) {
        this.space = space;
        this.n = n;
        this.d = d;
        this.opaqueWrites = opaqueWrites;
    }

    private static Octagon empty(Layout space, int n) {
        Octagon a = new Octagon(space, n, new long[n * n], false);
        Arrays.fill(a.d, INF);
        for (int i = 0; i < n; i++) a.d[i * n + i] = 0;
        return a;
    }

    static Octagon top(Layout space) { return empty(space, 2 * space.size()).close(); }

    Octagon copy() {
        Octagon out = new Octagon(space, n, d.clone(), opaqueWrites);
        out.quotients = quotients;
        return out;
    }

    /** Move a closed fact between layouts in the same context. The retained
     * principal submatrix already includes paths through departing coordinates.
     * Restore a missing scale from its base when available. If the base
     * was also absent at the previous point, range falls back to type bounds. */
    Octagon relayout(Layout target) {
        if (space == target) return this;
        if (space.plan != target.plan) throw new IllegalArgumentException("Different method contexts");
        int m = 2 * target.size();
        int[] rows = new int[m];
        long[] upper = new long[m];
        for (int i = 0; i < m; i += 2) {
            Dim x = target.dim(i);
            int old = space.node(x.var(), x.factor());
            rows[i] = old;
            rows[i ^ 1] = old < 0 ? -1 : old ^ 1;
            if (old < 0) {
                Range fresh = range(x.var()).times(x.factor());
                upper[i] = fresh.high;
                upper[i ^ 1] = -fresh.low;
            } else {
                upper[i] = bound(old, old ^ 1) / 2;
                upper[i ^ 1] = bound(old ^ 1, old) / 2;
            }
        }
        long[] matrix = new long[m * m];
        for (int i = 0; i < m; i++) for (int j = 0; j < m; j++) {
            if (i != j) matrix[i * m + j] = rows[i] >= 0 && rows[j] >= 0
                    ? bound(rows[i], rows[j]) : upper[i] + upper[j ^ 1];
        }
        Octagon out = new Octagon(target, m, matrix, opaqueWrites);
        out.quotients = quotients;
        if (!quotients.isEmpty()) out.dropQuotients(q -> target.node(q.result()) < 0
                || target.node(q.dividend()) < 0);
        return out;
    }

    private void checkLayout(Octagon other) {
        if (space != other.space) throw new IllegalArgumentException("Mismatched DBM layouts");
    }

    boolean same(Octagon other) {
        return other != null && space == other.space && opaqueWrites == other.opaqueWrites && quotients.equals(other.quotients)
                && Arrays.equals(d, other.d);
    }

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
        if (space.plan.mode == Mode.INTERVAL) {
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
        for (var q : quotients) {
            int i = space.node(q.result(), Math.abs(q.divisor()));
            int j = space.node(q.dividend());
            if (i < 0 || j < 0) continue;
            if (q.divisor() < 0) i ^= 1;
            // A strictly positive product implies a positive dividend.
            // A zero quotient is compatible with either sign of dividend.
            if (bound(i ^ 1, i) < 0 || bound(j ^ 1, j) <= 0) changed |= constrain(i, j, 0);
            if (bound(i, i ^ 1) < 0 || bound(j, j ^ 1) <= 0) changed |= constrain(j, i, 0);
        }
        for (List<Cell> group : space.groups) {
            long best = INF;
            for (Cell c : group) best = Math.min(best, Math.floorDiv(bound(c.row(), c.col()), c.factor()));
            for (Cell c : group) changed |= constrain(c.row(), c.col(), best * c.factor());
        }
        return changed;
    }

    /** Add x - y <= c. Constant and omitted coordinates use their interval bounds. */
    boolean assume(Var x, Var y, long c) {
        int i = space.node(x), j = space.node(y);
        Range a = range(x), b = range(y);
        if (a.low - b.high > c) return false;
        if (i >= 0 && j >= 0) {
            constrain(i, j, c);
            // Encode the guard on the quotient's natural scale as well.
            // This does not depend on the sign or identity of the dividend.
            for (var q : quotients) if (q.result() == x || q.result() == y) {
                int f = Math.abs(q.divisor());
                int u = space.node(x, f), v = space.node(y, f);
                if (u >= 0 && v >= 0) constrain(u, v, f * c);
            }
        } else if (i >= 0) constrain(i, i ^ 1, 2 * (b.high + c));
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
        return out.assume(index, array, -1) ? out.close() : null;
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

    /** Opaque effects propagate through wrappers even when they name no fields. */
    Octagon havoc() {
        if (!space.plan.heap.enabled) return this;
        Octagon out = copy();
        out.opaqueWrites = true;
        for (int i = 0; i < n; i++) if (space.plan.heap.invalidatedByUnknown(space.dim(i).var())) {
            for (int j = 0; j < n; j++) if (i != j) out.d[i * n + j] = out.d[j * n + i] = INF;
        }
        return out.close();
    }

    /** A load observes both the selected heap cell(s) and the current path.
     * Intersect their facts without overwriting either source on a repeated read. */
    Octagon equate(Var x, Var y) {
        Octagon out = null;
        for (int i = 0; i < n; i += 2) if (space.dim(i).var() == x) {
            int j = space.node(y, space.dim(i).factor());
            if (j < 0 || (bound(i, j) <= 0 && bound(j, i) <= 0)) continue;
            if (out == null) out = copy();
            out.constrain(i, j, 0);
            out.constrain(j, i, 0);
        }
        return out == null ? this : out.close();
    }

    private void dropQuotients(Predicate<Quotient> killed) {
        if (quotients.stream().noneMatch(killed)) return;
        quotients = new HashSet<>(quotients);
        quotients.removeIf(killed);
    }

    private void kill(Var x) {
        if (!quotients.isEmpty()) dropQuotients(q -> q.result() == x || q.dividend() == x);
    }

    /** x = a / k. Java truncates toward zero, so k*x - a = -(a % k). */
    Octagon divide(Var x, Var a, int k) {
        if (k == 0) return null;
        Range dividend = range(a);
        if (k == 1 || k == -1) {
            if (k == -1 && dividend.singleton() && dividend.low == Integer.MIN_VALUE)
                return assign(x, dividend);
            return assign(x, dividend.times(k), a, k, 0);
        }
        long lo = dividend.low / k, hi = dividend.high / k;
        Range value = new Range(Math.min(lo, hi), Math.max(lo, hi));
        long factor = Math.abs((long) k);
        int i = factor <= MAX_FACTOR ? space.node(x, (int) factor) : -1;
        int j = space.node(a);
        if (i < 0 || j < 0) return assign(x, value);

        Octagon out = copy();
        out.reset(x, value);
        long limit = factor - 1;
        Range delta = new Range(dividend.high > 0 ? -limit : 0, dividend.low < 0 ? limit : 0);
        // relate reads the old row even for an in-place division.
        relate(out, k < 0 ? i ^ 1 : i, j, delta);
        if (x != a) {
            out.quotients = new HashSet<>(out.quotients);
            out.quotients.add(new Quotient(x, a, k));
        }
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
            out.kill(x);
            // Translate every signed copy simultaneously, including the scaled coordinates.
            long[] off = new long[n];
            for (int i = 0; i < n; i++) if (space.dim(i).var() == x) off[i] = space.coefficient(i) * c;
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                out.d[i * n + j] += off[i] - off[j];
            return out.close();
        }
        out.reset(x, r);
        if (y == null) return out.close();
        for (int i = 0; i < n; i += 2) if (space.dim(i).var() == x) {
            int f = space.coefficient(i);
            if (Math.abs(k) * f > MAX_FACTOR) continue;
            int j = space.node(y, (int) Math.abs(k) * f);
            if (j < 0) continue;
            if (k < 0) j ^= 1;
            relate(out, i, j, new Range(f * c, f * c));
        }
        return out.close();
    }

    // Private copy only. Kill both signs of every scale before installing any bounds.
    private void reset(Var x, Range r) {
        kill(x);
        for (int i = 0; i < n; i++) if (space.dim(i).var() == x) {
            for (int j = 0; j < n; j++) if (i != j) d[i * n + j] = d[j * n + i] = INF;
        }
        for (int i = 0; i < n; i += 2) if (space.dim(i).var() == x)
            restrict(i, r.times(space.coefficient(i)));
    }

    /** x = a +/- b. Bound x - a by +/- b and x - (+/- b) by a.
     * Both operand ranges and rows refer to the pre-state. */
    Octagon assignBinary(Var x, Var a, Var b, boolean sum) {
        if (space.node(x) < 0) return this;
        Range r = binary(a, b, sum);
        if (!r.fits()) return forget(x);
        Range left = range(a), right = range(b).times(sum ? 1 : -1);
        Octagon out = copy();
        out.reset(x, r);
        for (int i = 0; i < n; i += 2) if (space.dim(i).var() == x) {
            int f = space.coefficient(i);
            int j = space.node(a, f), k = space.node(b, f);
            if (j >= 0) relate(out, i, j, right.times(f));
            if (k >= 0) relate(out, i, sum ? k : k ^ 1, left.times(f));
        }
        return out.close();
    }

    // out[i] - old[j] is in delta. If both refer to x, preserve relations
    // to unaffected coordinates via the old row, never to the new x itself.
    private void relate(Octagon out, int i, int j, Range delta) {
        Var x = space.dim(i).var();
        if (space.dim(j).var() != x) {
            out.constrain(i, j, delta.high);
            out.constrain(j, i, -delta.low);
        } else {
            for (int t = 0; t < n; t++) if (space.dim(t).var() != x) {
                out.constrain(i, t, bound(j, t) + delta.high);
                out.constrain(t, i, bound(t, j) - delta.low);
            }
        }
    }

    /** Simultaneously rename a projection of source into this fact and intersect.
     * Bindings need not be one-to-one (aliased or repeated actuals, identity returns).
     * No Var index is ever interpreted in the other method's coordinate space.
     */
    record Binding(Var from, Var to) {}
    private record Coordinate(int from, int to) {}

    Octagon importFacts(Octagon source, List<Binding> bindings) {
        // Effects belong to the current invocation, so a new frame starts clean.
        return project(source, bindings, List.of(), Set.of(), false);
    }

    Octagon resume(Octagon exit, List<Binding> inputs, List<Binding> outputs, Set<Var> writes) {
        return project(exit, inputs, outputs, writes, exit.opaqueWrites);
    }

    /** Keep the old coordinates of updated locations until the exit relation has
     * been intersected with the caller. In particular, tail' = tail + 1 can imply
     * tail' <= length even if length was never passed to the increment method. */
    private Octagon project(Octagon source, List<Binding> inputs, List<Binding> outputs,
                            Set<Var> writes, boolean unknownEffects) {
        if (inputs.isEmpty() && outputs.isEmpty() && writes.isEmpty() && !unknownEffects) return this;
        // Specialize a shared exit to literal arguments, which have no coordinates.
        for (Binding b : inputs) {
            Integer literal = constant(b.to);
            if (literal != null) {
                source = source.restrictTo(b.from, new Range(literal, literal));
                if (source == null) return null;
            }
        }
        int[] post = new int[n];
        int size = n;
        for (int i = 0; i < n; i += 2) {
            Var v = space.dim(i).var();
            boolean changed = writes.contains(v) || unknownEffects && space.plan.heap.invalidatedByUnknown(v);
            post[i] = changed ? size : i;
            post[i ^ 1] = post[i] ^ 1;
            if (changed) size += 2;
        }
        Octagon joint = size == n ? copy() : empty(space, size);
        if (size != n) {
            for (int i = 0; i < n; i++) System.arraycopy(d, i * n, joint.d, i * size, n);
            for (int i = 0; i < n; i += 2) if (post[i] != i) {
                Dim dim = space.dim(i);
                joint.restrict(post[i], type(dim.var()).times(dim.factor()));
            }
        }
        List<Coordinate> coords = new ArrayList<>();
        bind(source, inputs, null, joint, coords);
        bind(source, outputs, post, joint, coords);
        for (Coordinate a : coords) {
            for (Coordinate b : coords)
                joint.constrain(a.to, b.to, source.bound(a.from, b.from));
        }
        Octagon out = joint;
        if (size != n) {
            if (!joint.tighten()) return null;
            out = copy();
            for (int i = 0; i < n; i++) for (int j = 0; j < n; j++)
                out.d[i * n + j] = joint.bound(post[i], post[j]);
        }
        if (!out.quotients.isEmpty()) out.dropQuotients(q ->
                writes.contains(q.result()) || writes.contains(q.dividend()));
        out.opaqueWrites = opaqueWrites || unknownEffects;
        return out.close();
    }

    private void bind(Octagon source, List<Binding> bindings, int[] post, Octagon joint,
                      List<Coordinate> coords) {
        for (Binding b : bindings) {
            if (space.node(b.to) < 0) continue;
            Range range = source.range(b.from);
            for (int i = 0; i < n; i += 2) {
                if (space.dim(i).var() != b.to) continue;
                int to = post == null ? i : post[i];
                int factor = space.coefficient(i);
                joint.restrict(to, range.times(factor));
                int from = source.space.node(b.from, factor);
                if (from >= 0) {
                    coords.add(new Coordinate(from, to));
                    coords.add(new Coordinate(from ^ 1, to ^ 1));
                }
            }
        }
    }

    Octagon join(Octagon rhs) {
        if (rhs == null || this == rhs) return this;
        checkLayout(rhs);
        Octagon result = !opaqueWrites && rhs.opaqueWrites ? copy() : null;
        if (result != null) result.opaqueWrites = true;
        if (!quotients.isEmpty() && !rhs.quotients.containsAll(quotients)) {
            if (result == null) result = copy();
            result.dropQuotients(q -> !rhs.quotients.contains(q));
        }
        for (int i = 0; i < d.length; i++) if (d[i] < rhs.d[i]) {
            if (result == null) result = copy();
            result.d[i] = rhs.d[i];
        }
        return result == null ? this : result;
    }

    Octagon widen(Octagon next) {
        checkLayout(next);
        Octagon raw = copy();
        raw.opaqueWrites |= next.opaqueWrites;
        if (!quotients.isEmpty()) raw.dropQuotients(q -> !next.quotients.contains(q));
        for (int i = 0; i < d.length; i++) if (d[i] < next.d[i]) raw.d[i] = INF;
        return raw;
    }

    Octagon intersect(Octagon other) {
        checkLayout(other);
        Octagon out = copy();
        for (int i = 0; i < d.length; i++) out.d[i] = Math.min(d[i], other.d[i]);
        return out.close();
    }
}
