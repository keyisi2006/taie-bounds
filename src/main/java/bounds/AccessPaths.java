package bounds;

import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.ClassType;

import java.util.*;

import static bounds.PointerAnalysis.Instance;
import static bounds.PointsTo.Access;

/**
 * One-hop facts for the current value of a reference. A path denotes one
 * field per concrete state, even when its receiver has no unique heap cell.
 * Object cells still carry facts through arbitrary chains of references.
 */
final class AccessPaths {
    record Path(Var base, JField field) {}
    record Update(Var target, Var source, boolean weak) {}

    final Map<Path, Var> cells = new LinkedHashMap<>();
    private final Set<Access> effects = new LinkedHashSet<>();
    final Set<Var> mutable = new HashSet<>();
    final Set<Var> imports = new HashSet<>();
    final Set<Var> snapshots = new LinkedHashSet<>();
    final Map<LoadField, Var> reads = new HashMap<>();
    final Map<Stmt, List<Update>> updates = new HashMap<>();
    final Map<Stmt, Set<Var>> uses = new HashMap<>();
    final Map<Invoke, Map<Instance, FieldFlow>> flows = new HashMap<>();
    // A callee can modify fields before throwing. Return projections apply
    // only to the normal successor, even when the result is a reference.
    final Map<Invoke, Set<Var>> written = new HashMap<>();
    final Map<Invoke, Set<Var>> returned = new HashMap<>();
    final Map<Invoke, Set<Var>> clobbers = new HashMap<>();

    Collection<Var> variables() { return cells.values(); }

    boolean add(HeapPlan heap, Path path) {
        if (path.base.isConst() || cells.containsKey(path)) return false;
        var ir = heap.owner.cfg.getIR();
        int id = ir.getVars().size() + heap.cells.size() + cells.size();
        Var v = new Var(ir.getMethod(), "@path" + id + "_" + path.field.getName(), path.field.getType(), id);
        cells.put(path, v);
        if (!path.field.isFinal() || ir.getMethod().isConstructor()) mutable.add(v);
        return true;
    }

    private static Path path(FieldStmt<?, ?> op, Access a) {
        return new Path(((InstanceFieldAccess) op.getFieldAccess()).getBase(), a.field());
    }

    private static Var copied(Stmt s) {
        if (s instanceof Copy copy) return copy.getRValue();
        if (s instanceof Cast cast) return cast.getRValue().getValue();
        return null;
    }

    static Var actual(Instance callee, Invoke call, Var formal) {
        var ir = callee.cfg.getIR();
        if (formal == ir.getThis() && call.getInvokeExp() instanceof InvokeInstanceExp exp)
            return exp.getBase();
        int index = ir.getParams().indexOf(formal);
        return index < 0 ? null : call.getInvokeExp().getArg(index);
    }

    static void plan(Map<Instance, HeapPlan> plans, PointerAnalysis pointers) {
        for (var heap : plans.values()) {
            var paths = heap.paths;
            for (Stmt s : heap.owner.cfg.getIR()) {
                if (!(s instanceof FieldStmt<?, ?> op) || op.isStatic()) continue;
                Access a = heap.owner.accesses.get(op);
                if (a == null) continue;
                if (s instanceof StoreField) paths.effects.add(a);
                if (s instanceof LoadField ld && !heap.locals.contains(ld.getLValue())) continue;
                // A singleton already has a coordinate. Final paths can also
                // survive opaque calls that discard the ordinary heap.
                if (!heap.precise(a) || (s instanceof LoadField && a.field().isFinal()))
                    paths.add(heap, path(op, a));
            }
        }
        // Propagate demands through reference copies, including cast temporaries,
        // and along mutable receiver/parameter paths. HeapPlan already covers
        // immutable fields needed to carry facts across pruned inputs.
        boolean changed;
        do {
            changed = false;
            for (HeapPlan heap : plans.values()) {
                var paths = heap.paths;
                for (Stmt s : heap.owner.cfg.getIR()) {
                    if (s instanceof Invoke call) {
                        var dispatch = heap.owner.calls.get(call);
                        if (dispatch == null) continue;
                        // Keep final fields across wrappers such as return g(p).
                        // This only selects candidates, never asserts an equality.
                        var ir = heap.owner.cfg.getIR();
                        Var result = call.getResult();
                        boolean forwards = result != null && ir.getReturnVars().contains(result);
                        for (var target : dispatch.targets()) {
                            var callee = plans.get(target.owner()).paths;
                            changed |= paths.effects.addAll(callee.effects);
                            for (var key : List.copyOf(callee.cells.keySet())) {
                                Var base = actual(target.owner(), call, key.base);
                                if (base == null) continue;
                                if (key.field.isFinal() && !(forwards && ir.isThisOrParam(base)
                                        && !heap.reassigned.contains(base))) continue;
                                changed |= paths.add(heap, new Path(base, key.field));
                            }
                            // Carry demand backwards through reference-valued returns.
                            if (result != null && result.getType() instanceof ClassType) {
                                for (var key : List.copyOf(paths.cells.keySet())) {
                                    if (key.base != result) continue;
                                    for (Var v : target.owner().cfg.getIR().getReturnVars())
                                        changed |= callee.add(plans.get(target.owner()), new Path(v, key.field));
                                }
                            }
                        }
                    } else if (copied(s) != null && s.getDef().orElse(null) instanceof Var dst) {
                        for (var key : List.copyOf(paths.cells.keySet()))
                            if (key.base == dst) changed |= paths.add(heap, new Path(copied(s), key.field));
                    }
                }
            }
        } while (changed);

        var returns = new ReturnLiveness();
        for (HeapPlan heap : plans.values())
            heap.paths.prepare(heap, plans, pointers, returns);
        for (HeapPlan heap : plans.values()) heap.paths.effects.clear();
        returns.solve(plans.values());
    }

    void use(Stmt s, Var v) {
        uses.computeIfAbsent(s, ignored -> new LinkedHashSet<>()).add(v);
    }

    private void update(Stmt s, Var v, Var source, boolean weak) {
        updates.computeIfAbsent(s, ignored -> new ArrayList<>()).add(new Update(v, source, weak));
    }

    private void prepare(HeapPlan heap, Map<Instance, HeapPlan> plans, PointerAnalysis pointers,
                         ReturnLiveness returns) {
        var owner = heap.owner;
        for (Stmt s : owner.cfg.getIR()) {
            if (s.getDef().orElse(null) instanceof Var dst && dst.getType() instanceof ClassType) {
                // Rebinding a reference kills all its old paths. Only a copy or
                // cast can directly transport paths from another local.
                for (var e : cells.entrySet()) if (e.getKey().base == dst) {
                    Var from = cells.get(new Path(copied(s), e.getKey().field));
                    update(s, e.getValue(), from, false);
                }
            }
            if (s instanceof Invoke call && owner.calls.containsKey(call)) {
                var targets = owner.calls.get(call).targets();
                // Every projection must see the same set of possible writes,
                // including those of targets later in the dispatch order.
                for (var edge : targets) collectClobbers(heap, call, plans.get(edge.owner()), pointers);
                for (var edge : targets) {
                    var flow = FieldFlow.plan(heap, call, plans.get(edge.owner()), edge, pointers, returns);
                    if (!flow.empty()) flows.computeIfAbsent(call, ignored -> new HashMap<>()).put(edge.owner(), flow);
                }
            }
            if (!(s instanceof FieldStmt<?, ?> op) || op.isStatic()) continue;
            Access a = owner.accesses.get(op);
            if (a == null) continue;
            Path direct = path(op, a);
            if (op instanceof LoadField ld) {
                Var v = cells.get(direct);
                if (v != null && heap.locals.contains(ld.getLValue())) {
                    reads.put(ld, v);
                    use(s, v);
                }
            } else if (op instanceof StoreField store) {
                for (var e : cells.entrySet()) {
                    var key = e.getKey();
                    if (key.field != a.field()) continue;
                    Access other = pointers.accessAt(owner, s, key.base, key.field);
                    boolean strong = key.base == direct.base || a.mustAlias(other);
                    if (strong || a.mayAlias(other))
                        update(s, e.getValue(), store.getRValue(), !strong);
                }
            }
        }
    }

    private void collectClobbers(HeapPlan heap, Invoke call, HeapPlan target, PointerAnalysis pointers) {
        var callee = target.paths;
        for (var e : cells.entrySet()) {
            var path = e.getKey();
            // In ordinary Java, a final instance field can only be assigned
            // during construction of that very object. A nested allocation
            // cannot modify a final field of an existing receiver, even at TOP.
            if (path.field.isFinal() && !(target.owner.cfg.getIR().getMethod().isConstructor()
                    && call.getInvokeExp() instanceof InvokeInstanceExp exp && exp.getBase() == path.base))
                continue;
            Access a = pointers.accessAt(heap.owner, call, path.base, path.field);
            if (callee.effects.stream().anyMatch(a::mayAlias))
                clobbers.computeIfAbsent(call, ignored -> new HashSet<>()).add(e.getValue());
        }
    }

    FieldFlow flow(Invoke call, Instance target) {
        return flows.getOrDefault(call, Map.of()).getOrDefault(target, FieldFlow.EMPTY);
    }

    Octagon apply(Stmt s, Octagon in) {
        for (var change : updates.getOrDefault(s, List.of())) {
            if (in.space.node(change.target) < 0) continue;
            Var src = change.source;
            var assigned = src == null ? in.forget(change.target)
                    : in.assign(change.target, in.range(src), src, 1, 0);
            in = change.weak ? in.join(assigned) : assigned;
        }
        return in;
    }
}
