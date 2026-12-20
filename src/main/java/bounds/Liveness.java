package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Stmt;

import java.util.*;

/** Backward liveness over the numeric candidates of one context.
 * A bit is an index in the uncapped plan, never a row of a compact DBM. */
final class Liveness {
    private final Map<Stmt, Layout> inputs = new HashMap<>();
    private final Map<Stmt, Layout> transfers = new HashMap<>();
    final Layout abruptExit;
    long cells;
    int peak;
    boolean truncated;

    Liveness(Dimensions plan) {
        var cfg = plan.heap.owner.cfg;
        var paths = plan.heap.paths;
        BitSet pathBits = new BitSet();
        paths.variables().forEach(v -> include(pathBits, plan, v));
        BitSet pinned = pinned(plan, pathBits);
        var exceptions = plan.heap.owner.exceptions;
        BitSet exports = (BitSet) pinned.clone();
        paths.snapshots.forEach(v -> include(exports, plan, v));
        Map<Stmt, BitSet> live = new HashMap<>();
        var order = new ArrayList<Stmt>();
        for (Stmt s : cfg) {
            BitSet uses = (BitSet) pinned.clone();
            for (var use : s.getUses()) if (use instanceof Var v) {
                include(uses, plan, v);
                // Later uses of a quotient can determine the remainder's sign.
                for (var q : plan.quotients.getOrDefault(v, List.of())) include(uses, plan, q.dividend());
            }
            for (Var v : paths.uses.getOrDefault(s, Set.of())) include(uses, plan, v);
            live.put(s, uses);
            order.add(s);
        }

        // Strong writes and reference rebindings kill the old path. A weak
        // store may leave it untouched. Copy only the demanded suffixes.
        Collections.reverse(order);
        boolean changed;
        do {
            changed = false;
            for (Stmt s : order) {
                BitSet out = new BitSet();
                for (Stmt succ : cfg.getSuccsOf(s)) out.or(live.get(succ));
                int def = definition(plan, s);
                if (def >= 0) out.clear(def);
                for (var change : paths.updates.getOrDefault(s, List.of())) {
                    int i = plan.index(change.target());
                    if (!out.get(i)) continue;
                    if (!change.weak()) out.clear(i);
                    if (change.source() != null) include(out, plan, change.source());
                }
                // A failed definition has not overwritten its old target.
                // Account for handler demand only after normal-edge kills.
                for (Stmt handler : exceptions.handlers(s)) out.or(live.get(handler));
                if (exceptions.escaping().contains(s)) out.or(exports);
                out.andNot(live.get(s));
                if (!out.isEmpty()) {
                    live.get(s).or(out);
                    changed = true;
                }
            }
        } while (changed);

        // A future read alone does not justify a path before its first
        // observation. Intersect backward demand with forward availability.
        if (!pathBits.isEmpty()) {
            prunePaths(plan, order, live, pathBits);
            // A scaled path has exactly the lifetime of its base, including
            // the temporary output layout at redefinitions.
            for (int i = 0; i < plan.dims.size(); i++) {
                var d = plan.dims.get(i);
                int base = plan.index(d.var());
                if (d.factor() == 1 || !pathBits.get(base)) continue;
                pathBits.set(i);
                if (exports.get(base)) exports.set(i);
                for (BitSet bits : live.values()) if (bits.get(base)) bits.set(i);
            }
        }

        abruptExit = exceptions.escaping().isEmpty() ? null : new Layout(plan, exports);
        if (abruptExit != null && exports.cardinality() > Layout.MAX_DIMS) truncated = true;
        Map<BitSet, Layout> layouts = new HashMap<>();
        for (Stmt s : order) {
            if (s == cfg.getExit()) continue;
            BitSet bits = live.get(s);
            Layout input = layouts.computeIfAbsent(bits, b -> new Layout(plan, b));
            inputs.put(s, input);
            long n = 2L * input.size();
            cells += n * n;

            // Before projecting to a successor, evaluate the definition with
            // its sources still present, even for a dead result that may throw.
            int def = definition(plan, s);
            if (def >= 0 && !bits.get(def)) {
                bits = (BitSet) bits.clone();
                bits.set(def);
            }
            if (!pathBits.isEmpty()) {
                // A load, call or store may establish a new path on its way out.
                BitSet generated = new BitSet();
                for (Stmt next : cfg.getSuccsOf(s)) generated.or(live.get(next));
                for (Stmt handler : exceptions.handlers(s)) generated.or(live.get(handler));
                if (exceptions.escaping().contains(s)) generated.or(exports);
                generated.and(pathBits);
                generated.andNot(bits);
                if (!generated.isEmpty()) {
                    if (bits == live.get(s)) bits = (BitSet) bits.clone();
                    bits.or(generated);
                }
            }
            Layout work = layouts.computeIfAbsent(bits, b -> new Layout(plan, b));
            transfers.put(s, work);
            peak = Math.max(peak, work.size());
            truncated |= bits.cardinality() > Layout.MAX_DIMS;
        }
    }

    private static void prunePaths(Dimensions plan, List<Stmt> reverse, Map<Stmt, BitSet> live,
                                   BitSet pathBits) {
        var cfg = plan.heap.owner.cfg;
        var paths = plan.heap.paths;
        Map<Stmt, BitSet> available = new HashMap<>();
        for (Stmt s : reverse) available.put(s, new BitSet());
        BitSet entry = available.get(cfg.getEntry());
        paths.imports.forEach(v -> include(entry, plan, v));
        boolean changed;
        do {
            changed = false;
            for (int i = reverse.size() - 1; i >= 0; --i) {
                Stmt s = reverse.get(i);
                BitSet out = (BitSet) available.get(s).clone();
                for (var u : paths.updates.getOrDefault(s, List.of())) {
                    if (u.source() == null) out.clear(plan.index(u.target()));
                    else include(out, plan, u.target());
                }
                Var read = paths.reads.get(s);
                if (read != null) include(out, plan, read);
                for (Var v : paths.written.getOrDefault(s, Set.of())) include(out, plan, v);
                for (Var v : paths.returned.getOrDefault(s, Set.of())) include(out, plan, v);
                for (Stmt next : cfg.getSuccsOf(s)) changed |= union(available.get(next), out);
                for (Stmt handler : plan.heap.owner.exceptions.handlers(s)) {
                    BitSet failed = (BitSet) available.get(s).clone();
                    // A call can write fields before throwing, but cannot return a result.
                    for (Var v : paths.written.getOrDefault(s, Set.of())) include(failed, plan, v);
                    changed |= union(available.get(handler), failed);
                }
            }
        } while (changed);
        for (Stmt s : reverse) {
            BitSet inactive = (BitSet) pathBits.clone();
            inactive.andNot(available.get(s));
            live.get(s).andNot(inactive);
        }
    }

    private static boolean union(BitSet dest, BitSet source) {
        int old = dest.cardinality();
        dest.or(source);
        return old != dest.cardinality();
    }

    Layout input(Stmt s) { return inputs.get(s); }

    Layout transfer(Stmt s) { return transfers.get(s); }

    private static int definition(Dimensions plan, Stmt s) {
        return s.getDef().orElse(null) instanceof Var v ? plan.index(v) : -1;
    }

    private static void include(BitSet bits, Dimensions plan, Var v) {
        int i = plan.index(v);
        if (i >= 0) bits.set(i);
    }

    private static BitSet pinned(Dimensions plan, BitSet paths) {
        BitSet bits = new BitSet();
        // CallBinding can read these at exit, after the last explicit IR use.
        plan.heap.owner.cfg.getIR().getParams().forEach(v -> include(bits, plan, v));
        plan.heap.cells.values().forEach(v -> include(bits, plan, v));
        plan.snapshots.values().forEach(v -> include(bits, plan, v));
        // Dropping t and 2t after i = 2*t would lose the proof that i != 3.
        for (int i = 0; i < plan.dims.size(); i++) {
            var d = plan.dims.get(i);
            if (d.factor() > 1 && !paths.get(plan.index(d.var()))) {
                bits.set(i);
                include(bits, plan, d.var());
            }
        }
        return bits;
    }
}
