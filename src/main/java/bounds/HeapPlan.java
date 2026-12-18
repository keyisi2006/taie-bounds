package bounds;

import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.IntType;

import java.util.*;

import static bounds.PointerAnalysis.Instance;
import static bounds.PointerAnalysis.Target;
import static bounds.PointsTo.*;

/** Select the numeric slice of the heap separately for each method context.
 * All identities here are stage-1 locations, shared across call boundaries. */
final class HeapPlan {
    final Instance owner;
    final boolean enabled;
    final Set<Var> locals = new LinkedHashSet<>();
    final Map<HeapLoc, Var> cells = new LinkedHashMap<>();
    final Set<HeapLoc> writes = new LinkedHashSet<>();
    final Set<Var> reassigned = new HashSet<>();

    private boolean shareReceiver;
    private final Set<HeapLoc> needed = new LinkedHashSet<>();
    private final Map<Var, Set<Var>> dependencies = new HashMap<>();
    private final List<StoreField> stores = new ArrayList<>();

    private HeapPlan(Instance owner, boolean inter, boolean enabled) {
        this.owner = owner;
        this.enabled = enabled;
        var ir = owner.cfg.getIR();
        shareReceiver = enabled && receiverOnly();
        // Give actual access operands priority when reaching the dimension cap.
        for (Stmt s : ir) {
            var a = Dimensions.access(s);
            if (a != null) {
                require(a.getBase());
                require(a.getIndex());
            }
        }
        for (Stmt s : ir) {
            if (s instanceof StoreField store && owner.accesses.containsKey(store)) stores.add(store);
            if (s.getDef().orElse(null) instanceof Var v && numeric(v)) {
                if (ir.isThisOrParam(v)) reassigned.add(v);
                var sources = dependencies.computeIfAbsent(v, ignored -> new LinkedHashSet<>());
                for (var use : s.getUses()) if (use instanceof Var u && numeric(u)) sources.add(u);
            }
            if (s instanceof If || s instanceof SwitchStmt)
                for (var use : s.getUses()) if (use instanceof Var v) require(v);
            if (inter && s instanceof Invoke call) {
                call.getInvokeExp().getArgs().forEach(this::require);
                if (call.getResult() != null) require(call.getResult());
            }
            if (inter && s instanceof Return ret && ret.getValue() != null) require(ret.getValue());
        }
        if (inter) ir.getParams().forEach(this::require);
    }

    // In a leaf method whose only heap operations are on this, a definite
    // receiver at each incoming edge lets all this.f locations share one
    // coordinate. A single invocation can never observe two of those cells.
    // A mixed receiver at even one edge disables this optimization.
    private boolean receiverOnly() {
        if (owner.root || owner.cfg.getIR().getThis() == null || !owner.barriers.isEmpty()
                || !owner.cfg.getIR().getExceptionEntries().isEmpty()
                || owner.accesses.values().stream().noneMatch(a -> a.locations().size() > 1)) return false;
        for (Stmt s : owner.cfg.getIR()) {
            if (s.getDef().orElse(null) == owner.cfg.getIR().getThis()) return false;
            if (s instanceof Invoke call && !PointerAnalysis.objectConstructor(call)) return false;
            if (s instanceof New n && n.getRValue() instanceof NewInstance) return false;
            if (s instanceof FieldStmt<?, ?> field && (!(field.getFieldAccess() instanceof InstanceFieldAccess a)
                    || a.getBase() != owner.cfg.getIR().getThis())) return false;
        }
        for (var access : owner.accesses.values()) {
            if (access.locations().isEmpty() || access.locations().stream().anyMatch(HeapLoc::summary)) return false;
        }
        return true;
    }

    boolean carries(Target edge, HeapLoc loc) {
        return edge.output(loc) && (!shareReceiver
                || loc instanceof InstanceField f && f.object().equals(edge.receiver()));
    }

    private static boolean numeric(Var v) {
        return !v.isConst() && (Dimensions.integer(v) || v.getType() instanceof ArrayType);
    }

    private boolean require(Var v) { return numeric(v) && locals.add(v); }

    private void traceLoads(Map<JField, Set<HeapLoc>> observed) {
        var todo = new ArrayDeque<>(locals);
        while (!todo.isEmpty()) {
            for (Var u : dependencies.getOrDefault(todo.removeFirst(), Set.of()))
                if (require(u)) todo.addLast(u);
        }
        if (!enabled) return;
        owner.accesses.forEach((op, access) -> {
            if (op instanceof LoadField load && locals.contains(load.getLValue())) {
                needed.addAll(access.locations());
                observed.computeIfAbsent(access.field(), ignored -> new LinkedHashSet<>())
                        .addAll(access.locations());
            }
        });
    }

    private boolean traceStores(Map<JField, Set<HeapLoc>> observed) {
        boolean changed = false;
        for (var store : stores) {
            Access access = owner.accesses.get(store);
            for (var loc : observed.getOrDefault(access.field(), Set.of())) {
                if (access.mayWrite(loc)) {
                    writes.add(loc);
                    changed |= require(store.getRValue());
                }
            }
        }
        return changed;
    }

    static Map<Instance, HeapPlan> select(Collection<Instance> owners, boolean inter, boolean enabled) {
        Map<Instance, HeapPlan> plans = new LinkedHashMap<>();
        for (Instance owner : owners) plans.put(owner, new HeapPlan(owner, inter, enabled));
        for (var p : plans.values()) {
            for (var call : p.owner.calls.values()) {
                for (var edge : call.targets()) {
                    if (edge.receiver() == null) plans.get(edge.owner()).shareReceiver = false;
                }
            }
        }
        // A live field store can make its RHS (including other loads) live.
        Map<JField, Set<HeapLoc>> observed = new LinkedHashMap<>();
        boolean changed;
        do {
            changed = false;
            for (var p : plans.values()) p.traceLoads(observed);
            for (var p : plans.values()) changed |= p.traceStores(observed);
        } while (changed);

        Map<New, Set<HeapLoc>> initialized = new HashMap<>();
        for (var group : observed.values()) {
            for (var loc : group) {
                if (loc instanceof InstanceField f && f.object().site() != null)
                    initialized.computeIfAbsent(f.object().site(), ignored -> new LinkedHashSet<>()).add(f);
            }
        }
        for (var p : plans.values()) {
            for (Stmt s : p.owner.cfg.getIR()) {
                if (s instanceof New n && n.getRValue() instanceof NewInstance)
                    p.writes.addAll(initialized.getOrDefault(n, Set.of()));
            }
        }
        // Bring input dependencies and write effects up to callers. Push demand
        // for outputs down only through a callee that may actually modify them.
        // This includes objects allocated by a factory and returned via a field.
        do {
            changed = false;
            for (var caller : plans.values()) {
                for (var call : caller.owner.calls.values()) {
                    for (var edge : call.targets()) {
                        var callee = plans.get(edge.owner());
                        if (callee == caller) continue;
                        for (var loc : callee.writes)
                            if (callee.carries(edge, loc)) changed |= caller.writes.add(loc);
                        for (var loc : callee.needed) {
                            if (edge.input(loc) && callee.carries(edge, loc))
                                changed |= caller.needed.add(loc);
                        }
                        for (var loc : caller.needed) {
                            if (callee.writes.contains(loc) && callee.carries(edge, loc))
                                changed |= callee.needed.add(loc);
                        }
                    }
                }
            }
        } while (changed);
        for (var p : plans.values()) {
            int id = p.owner.cfg.getIR().getVars().size();
            Map<JField, Var> shared = new HashMap<>();
            for (HeapLoc loc : p.needed) {
                JField f = loc.field();
                boolean group = p.shareReceiver && !loc.summary();
                Var v = group ? shared.get(f) : null;
                if (v == null) {
                    v = new Var(p.owner.cfg.getIR().getMethod(), "@heap" + id + "_" + f.getName(),
                            f.getType(), id++);
                    if (group) shared.put(f, v);
                }
                p.cells.put(loc, v);
            }
            p.dependencies.clear();
            p.stores.clear();
            p.needed.clear();
        }
        return plans;
    }

    Octagon allocate(New site, Octagon in) {
        Octagon out = in;
        for (var e : cells.entrySet()) {
            if (!(e.getKey() instanceof InstanceField f) || f.object().site() != site) continue;
            Var cell = e.getValue();
            // The latest instance starts at Java defaults. A null array gives
            // no usable length. Weak initialization retains older instances.
            Octagon initial = cell.getType() == IntType.INT
                    ? out.assign(cell, new Octagon.Range(0, 0)) : out.forget(cell);
            out = f.summary() && owner.repeated.contains(site) ? out.join(initial) : initial;
        }
        return out;
    }

    Octagon load(LoadField load, Octagon in) {
        Var dest = load.getLValue();
        Access access = owner.accesses.get(load);
        if (access == null || access.locations().isEmpty()) return in.forget(dest);
        Octagon joined = null;
        for (var loc : access.locations()) {
            Var field = cells.get(loc);
            if (field == null) return in.forget(dest);
            // Two reads of a summarized site can denote different objects.
            // Never derive x == y from a shared summary coordinate.
            Octagon read = loc.summary() ? in.assign(dest, in.range(field))
                    : in.assign(dest, in.range(field), field, 1, 0);
            if (shareReceiver) return read;
            joined = joined == null ? read : joined.join(read);
        }
        return joined;
    }

    Octagon store(StoreField store, Octagon in) {
        Access access = owner.accesses.get(store);
        if (access == null) return store.getFieldRef().resolveNullable() == null ? in.havoc() : in;
        Var rhs = store.getRValue();
        Octagon out = in;
        boolean updatedReceiver = false;
        for (var e : cells.entrySet()) {
            var loc = e.getKey();
            boolean shared = shareReceiver && !loc.summary();
            if ((shared && updatedReceiver) || !access.mayWrite(loc)) continue;
            Var target = e.getValue();
            Octagon written = loc.summary() ? out.assign(target, out.range(rhs))
                    : out.assign(target, out.range(rhs), rhs, 1, 0);
            updatedReceiver |= shared;
            out = shared || access.strong(loc) ? written : out.join(written);
        }
        return out;
    }
}
