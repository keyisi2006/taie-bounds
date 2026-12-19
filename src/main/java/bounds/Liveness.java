package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Stmt;

import java.util.*;

/** Backward liveness over the numeric candidates of one context.
 * A bit is an index in the uncapped plan, never a row of a compact DBM. */
final class Liveness {
    private final Map<Stmt, Layout> inputs = new HashMap<>();
    private final Map<Stmt, Layout> transfers = new HashMap<>();
    long cells;
    int peak;
    boolean truncated;

    Liveness(Dimensions plan) {
        var cfg = plan.heap.owner.cfg;
        BitSet pinned = pinned(plan);
        Map<Stmt, BitSet> live = new HashMap<>();
        var order = new ArrayList<Stmt>();
        for (Stmt s : cfg) {
            BitSet uses = (BitSet) pinned.clone();
            for (var use : s.getUses()) if (use instanceof Var v) include(uses, plan, v);
            // Transfer.le also reads the numerator at the following comparison.
            var div = plan.divisions.get(s);
            if (div != null) include(uses, plan, div.dividend());
            live.put(s, uses);
            order.add(s);
        }

        // IN starts at USE plus pinned coordinates. Only ordinary local
        // assignments kill a value. In particular, x = x + 1 keeps its use of x.
        Collections.reverse(order);
        boolean changed;
        do {
            changed = false;
            for (Stmt s : order) {
                BitSet out = new BitSet();
                for (Stmt succ : cfg.getSuccsOf(s)) out.or(live.get(succ));
                int def = definition(plan, s);
                if (def >= 0) out.clear(def);
                out.andNot(live.get(s));
                if (!out.isEmpty()) {
                    live.get(s).or(out);
                    changed = true;
                }
            }
        } while (changed);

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
            Layout work = layouts.computeIfAbsent(bits, b -> new Layout(plan, b));
            transfers.put(s, work);
            peak = Math.max(peak, work.size());
            truncated |= bits.cardinality() > Layout.MAX_DIMS;
        }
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

    private static BitSet pinned(Dimensions plan) {
        BitSet bits = new BitSet();
        // CallBinding can read these at exit, after the last explicit IR use.
        plan.heap.owner.cfg.getIR().getParams().forEach(v -> include(bits, plan, v));
        plan.heap.cells.values().forEach(v -> include(bits, plan, v));
        plan.snapshots.values().forEach(v -> include(bits, plan, v));
        // Dropping t and 2t after i = 2*t would lose the proof that i != 3.
        for (int i = 0; i < plan.dims.size(); i++) {
            var d = plan.dims.get(i);
            if (d.factor() > 1) {
                bits.set(i);
                include(bits, plan, d.var());
            }
        }
        return bits;
    }
}
