package bounds;

import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.exp.NewMultiArray;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.IntType;

import java.util.*;

import static bounds.PointerAnalysis.Instance;
import static bounds.PointerAnalysis.Target;
import static bounds.PointsTo.*;

/** Select the numeric slice of the heap separately for each method context.
 * All identities here are stage-1 locations, shared across call boundaries. */
final class HeapPlan {
    final Instance owner;
    final AccessPaths paths = new AccessPaths();
    final boolean enabled;
    final Set<Var> locals = new LinkedHashSet<>();
    final Map<HeapLoc, Var> cells = new LinkedHashMap<>();
    final Set<HeapLoc> writes = new LinkedHashSet<>();
    final Set<Var> reassigned = new HashSet<>();

    // Each group represents a single formal's field on this invocation.
    // Ungrouped locations (including summaries) retain ordinary heap semantics.
    private final Map<HeapLoc, Var> sharedBase = new HashMap<>();
    // Missing key = no demand. A nonempty set lists the stable formals
    // (including this) through which the location is read. An empty set
    // means the demand is unconditional and subsumes any formal origins.
    private final Map<HeapLoc, Set<Var>> needed = new LinkedHashMap<>();
    private final Map<Var, Set<Var>> dependencies = new HashMap<>();
    private final List<StoreField> stores = new ArrayList<>();

    private HeapPlan(Instance owner, boolean inter, boolean enabled) {
        this.owner = owner;
        this.enabled = enabled;
        var ir = owner.cfg.getIR();
        // Give actual access operands priority when reaching the dimension cap.
        for (Stmt s : ir) {
            var a = Dimensions.access(s);
            if (a != null) {
                require(a.getBase());
                require(a.getIndex());
            }
        }
        Set<Var> untrackedGuards = opaqueGuardResults();
        for (Stmt s : ir) {
            if (s instanceof StoreField store && owner.accesses.containsKey(store)) {
                stores.add(store);
                // Even a write with no known object can define a live access path.
                if (enabled && !store.isStatic() && !precise(owner.accesses.get(store)))
                    require(store.getRValue());
            }
            if (s.getDef().orElse(null) instanceof Var v && ir.isThisOrParam(v)) reassigned.add(v);
            if (s.getDef().orElse(null) instanceof Var v && numeric(v)) {
                // Known calls get their inputs below. An opaque result is
                // unconstrained, even when a later access needs its value.
                if (!(s instanceof Invoke call) || JavaModel.arrayClone(call) != null) {
                    var sources = dependencies.computeIfAbsent(v, ignored -> new LinkedHashSet<>());
                    for (var use : s.getUses()) if (use instanceof Var u && numeric(u)) sources.add(u);
                }
            }
            if (s instanceof If || s instanceof SwitchStmt) {
                for (var use : s.getUses()) {
                    if (use instanceof Var v && !untrackedGuards.contains(v)) require(v);
                }
            }
            requireNormalFlow(s);
            if (inter && s instanceof Invoke call) {
                var dispatch = owner.calls.get(call);
                // Preserve argument/return bindings for mixed dispatch, too.
                if (dispatch != null && !dispatch.targets().isEmpty()) {
                    call.getInvokeExp().getArgs().forEach(this::require);
                    if (call.getResult() != null) require(call.getResult());
                }
            }
            if (inter && s instanceof Return ret && ret.getValue() != null) require(ret.getValue());
        }
        if (inter) ir.getParams().forEach(this::require);
    }

    // Transfer can refine or block the normal successor even if the
    // result is used only by an opaque call.
    private void requireNormalFlow(Stmt s) {
        if (s instanceof New n) {
            if (n.getRValue() instanceof NewArray a) require(a.getLength());
            if (n.getRValue() instanceof NewMultiArray a) a.getLengths().forEach(this::require);
        } else if (s instanceof Binary b && b.getRValue() instanceof ArithmeticExp a
                && (a.getOperator() == ArithmeticExp.Op.DIV || a.getOperator() == ArithmeticExp.Op.REM)) {
            Integer divisor = Dimensions.constant(a.getOperand2());
            // Transfer checks for division by zero only for tracked results.
            if (divisor == null || divisor == 0) require(b.getLValue());
        }
    }

    /** A fresh unknown compared only to a literal cannot constrain another
     * coordinate. Keep the call and both CFG edges, dropping just the coordinate. */
    private Set<Var> opaqueGuardResults() {
        var ir = owner.cfg.getIR();
        Map<Var, Invoke> candidates = new HashMap<>();
        owner.calls.forEach((call, dispatch) -> {
            Var v = call.getResult();
            if (dispatch.opaque() && dispatch.targets().isEmpty() && v != null
                    && Dimensions.integer(v) && !ir.isThisOrParam(v)) candidates.put(v, call);
        });
        if (candidates.isEmpty()) return Set.of();

        Set<Var> tested = new HashSet<>();
        for (Stmt s : ir) {
            if (s.getDef().orElse(null) instanceof Var v && candidates.get(v) != s) candidates.remove(v);
            for (var use : s.getUses()) {
                if (!(use instanceof Var v)) continue;
                Invoke call = candidates.get(v);
                if (call == null) continue;
                if (!(s instanceof If test) || !tested.add(v) || !directLiteralTest(call, test))
                    candidates.remove(v);
            }
        }
        return candidates.keySet();
    }

    private boolean directLiteralTest(Invoke call, If test) {
        // A loop may revisit the same syntactic use without a fresh result.
        var preds = owner.cfg.getPredsOf(test);
        var cond = test.getCondition();
        return preds.size() == 1 && preds.contains(call)
                && (cond.getOperand1().isConst() || cond.getOperand2().isConst());
    }

    /** Coalesce only direct fields of stable formals in a leaf. The edge
     * must identify the object, even if different callers supply different
     * objects. An overlapping second base rules out sharing for that field. */
    private void selectGroups(List<Target> incoming) {
        var ir = owner.cfg.getIR();
        if (!enabled || owner.root || incoming.isEmpty() || !owner.barriers.isEmpty()
                || !ir.getExceptionEntries().isEmpty()) return;
        Set<Var> stable = new HashSet<>(incoming.get(0).exact().keySet());
        for (var edge : incoming)
            stable.removeIf(v -> edge.retained(v) == null || edge.retained(v).input());
        stable.removeAll(reassigned);
        if (stable.isEmpty()) return;
        for (Stmt s : ir) {
            if (s instanceof Invoke call && !PointerAnalysis.objectConstructor(call)) return;
            if (s instanceof New n && n.getRValue() instanceof NewInstance) return;
            if (s instanceof FieldStmt<?, ?> f && f.getFieldRef().resolveNullable() == null) return;
        }
        for (var e : owner.accesses.entrySet()) {
            if (!(e.getKey().getFieldAccess() instanceof InstanceFieldAccess inst)) continue;
            Var base = inst.getBase();
            Access access = e.getValue();
            if (!stable.contains(base) || access.locations().size() < 2
                    || access.locations().stream().anyMatch(HeapLoc::summary)) continue;
            boolean conflict = owner.accesses.entrySet().stream().anyMatch(other ->
                    other.getKey().getFieldAccess() instanceof InstanceFieldAccess ref
                            && ref.getBase() != base && access.mayAlias(other.getValue()));
            if (!conflict) for (var loc : access.locations()) sharedBase.put(loc, base);
        }
    }

    boolean precise(Access access) {
        var locs = access.locations();
        return !locs.isEmpty() && (sharedBase.containsKey(locs.get(0))
                || locs.size() == 1 && !locs.get(0).summary());
    }

    boolean carries(Target edge, HeapLoc loc) {
        Var base = sharedBase.get(loc);
        return edge.output(loc) && (base == null
                || ((InstanceField) loc).object().equals(edge.exact().get(base)));
    }

    private boolean numeric(Var v) {
        return !v.isConst() && (Dimensions.integer(v) || owner.model.carriesLength(v));
    }

    private boolean require(Var v) { return numeric(v) && locals.add(v); }

    private boolean need(HeapLoc loc, Var base) {
        var origins = needed.get(loc);
        if (origins != null && origins.isEmpty()) return false;
        if (base == null || !owner.cfg.getIR().isThisOrParam(base) || reassigned.contains(base)
                || !(loc instanceof InstanceField field) || field.summary() || field.object().input()
                || owner.created.get(field.object().id())) {
            needed.put(loc, Set.of());
            return true;
        }
        return needed.computeIfAbsent(loc, ignored -> new LinkedHashSet<>()).add(base);
    }

    private void traceLoads(Map<JField, Set<HeapLoc>> observed) {
        var todo = new ArrayDeque<>(locals);
        while (!todo.isEmpty()) {
            for (Var u : dependencies.getOrDefault(todo.removeFirst(), Set.of()))
                if (require(u)) todo.addLast(u);
        }
        if (!enabled) return;
        owner.accesses.forEach((op, access) -> {
            if (op instanceof LoadField load && locals.contains(load.getLValue())) {
                if (owner.model.arrays.length(load) != null) return;
                Var base = op.getFieldAccess() instanceof InstanceFieldAccess field ? field.getBase() : null;
                for (var loc : access.locations()) need(loc, base);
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

    /** Only read-only input demand can be filtered by a formal's identity.
     * Write effects and caller requests for outputs keep the full alias set. */
    private record CallEdge(HeapPlan caller, Invoke site, Target target, HeapPlan callee) {
        boolean propagate() {
            boolean changed = false;
            for (var loc : callee.writes)
                if (callee.carries(target, loc)) changed |= caller.writes.add(loc);
            for (var loc : callee.needed.keySet())
                if (target.input(loc) && callee.carries(target, loc))
                    changed |= propagateInput(loc);
            for (var loc : caller.needed.keySet())
                if (callee.writes.contains(loc) && callee.carries(target, loc))
                    changed |= callee.need(loc, null);
            return changed;
        }

        private boolean propagateInput(HeapLoc loc) {
            var origins = callee.needed.get(loc);
            if (origins.isEmpty() || callee.writes.contains(loc) || !(loc instanceof InstanceField field))
                return caller.need(loc, null);

            // Even a self edge can add origins, e.g. f(x,y) calling f(y,x).
            boolean changed = false;
            for (Var formal : caller == callee ? List.copyOf(origins) : origins) {
                Obj actual = target.exact().get(formal);
                if (actual != null && !actual.input() && !actual.equals(field.object())) continue;
                changed |= caller.need(loc, AccessPaths.actual(callee.owner, site, formal));
            }
            return changed;
        }

        // At a merged entry, one caller may supply o1.f and another o2.f.
        // Each missing cell joins to TOP. Preserve their common facts in
        // p.f before joining, and forward that path through any wrappers.
        boolean forwardPaths() {
            boolean changed = false;
            for (var entry : callee.needed.entrySet()) {
                var loc = entry.getKey();
                if (entry.getValue().isEmpty() || callee.writes.contains(loc)
                        || !target.input(loc) || !callee.carries(target, loc)) continue;
                for (Var formal : entry.getValue()) {
                    Var actual = AccessPaths.actual(callee.owner, site, formal);
                    boolean forwarded = actual != null
                            && caller.paths.cells.containsKey(new AccessPaths.Path(actual, loc.field()));
                    if (forwarded || !caller.needed.containsKey(loc))
                        changed |= callee.paths.add(callee, new AccessPaths.Path(formal, loc.field()));
                }
            }
            return changed;
        }
    }

    static Map<Instance, HeapPlan> select(Collection<Instance> owners, boolean inter, boolean enabled) {
        Map<Instance, HeapPlan> plans = new LinkedHashMap<>();
        for (Instance owner : owners) plans.put(owner, new HeapPlan(owner, inter, enabled));
        Map<Instance, List<Target>> incoming = new HashMap<>();
        List<CallEdge> edges = new ArrayList<>();
        for (var caller : plans.values()) {
            caller.owner.calls.forEach((site, call) -> {
                for (var target : call.targets()) {
                    incoming.computeIfAbsent(target.owner(), ignored -> new ArrayList<>()).add(target);
                    edges.add(new CallEdge(caller, site, target, plans.get(target.owner())));
                }
            });
        }
        incoming.forEach((owner, targets) -> plans.get(owner).selectGroups(targets));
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
        // Adding a new origin is a change even if the set of heap locations is unchanged.
        do {
            changed = false;
            for (var edge : edges) changed |= edge.propagate();
        } while (changed);
        for (var p : plans.values()) {
            int id = p.owner.cfg.getIR().getVars().size();
            Map<AccessPaths.Path, Var> shared = new HashMap<>();
            for (HeapLoc loc : p.needed.keySet()) {
                JField f = loc.field();
                Var base = p.sharedBase.get(loc);
                var key = base == null ? null : new AccessPaths.Path(base, f);
                Var v = shared.get(key);
                if (v == null) {
                    v = new Var(p.owner.cfg.getIR().getMethod(), "@heap" + id + "_" + f.getName(),
                            f.getType(), id++);
                    if (key != null) shared.put(key, v);
                }
                p.cells.put(loc, v);
            }
            p.dependencies.clear();
            p.stores.clear();
        }
        // Wait for final demands and heap variable IDs before adding paths.
        do {
            changed = false;
            for (var edge : edges) changed |= edge.forwardPaths();
        } while (changed);
        for (var p : plans.values()) p.needed.clear();
        return plans;
    }

    boolean invalidatedByUnknown(Var v) {
        return cells.containsValue(v) || paths.mutable.contains(v);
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
        Octagon out = readHeap(load, in);
        Var path = paths.reads.get(load);
        return path == null ? out : out.equate(load.getLValue(), path);
    }

    private Octagon readHeap(LoadField load, Octagon in) {
        Var dest = load.getLValue();
        Integer length = owner.model.arrays.length(load);
        if (length != null) return in.assign(dest, new Octagon.Range(length, length));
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
            if (sharedBase.containsKey(loc)) return read;
            joined = joined == null ? read : joined.join(read);
        }
        return joined;
    }

    Octagon store(StoreField store, Octagon in) {
        Access access = owner.accesses.get(store);
        if (access == null) return store.getFieldRef().resolveNullable() == null ? in.havoc() : in;
        Var rhs = store.getRValue();
        Octagon out = paths.apply(store, in);
        boolean updatedGroup = false;
        for (var e : cells.entrySet()) {
            var loc = e.getKey();
            boolean shared = sharedBase.containsKey(loc);
            if ((shared && updatedGroup) || !access.mayWrite(loc)) continue;
            Var target = e.getValue();
            Octagon written = loc.summary() ? out.assign(target, out.range(rhs))
                    : out.assign(target, out.range(rhs), rhs, 1, 0);
            updatedGroup |= shared;
            out = shared || access.strong(loc) ? written : out.join(written);
        }
        return out;
    }
}
