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
    private record Path(Var base, JField field) {}
    record Update(Var target, Var source, boolean weak) {}
    record Argument(Instance callee, Var actual, Var formal, boolean output) {}

    private final Map<Path, Var> cells = new LinkedHashMap<>();
    private final Set<Access> effects = new LinkedHashSet<>();
    final Set<Var> mutable = new HashSet<>();
    final Set<Var> imports = new HashSet<>();
    final Set<Var> snapshots = new LinkedHashSet<>();
    final Map<LoadField, Var> reads = new HashMap<>();
    final Map<Stmt, List<Update>> updates = new HashMap<>();
    final Map<Stmt, Set<Var>> uses = new HashMap<>();
    final Map<Invoke, List<Argument>> arguments = new HashMap<>();
    final Map<Invoke, Set<Var>> clobbers = new HashMap<>();

    Collection<Var> variables() { return cells.values(); }

    private boolean add(HeapPlan heap, Path path) {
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

    private static Var actual(Instance callee, Invoke call, Var formal) {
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
        // and along mutable receiver/parameter paths. Immutable fields need
        // no write-back through wrappers. Bind them only where both sides
        // already observe the path.
        boolean changed;
        do {
            changed = false;
            for (HeapPlan heap : plans.values()) {
                var paths = heap.paths;
                for (Stmt s : heap.owner.cfg.getIR()) {
                    if (s instanceof Invoke call) {
                        var dispatch = heap.owner.calls.get(call);
                        if (dispatch == null) continue;
                        for (var target : dispatch.targets()) {
                            var callee = plans.get(target.owner()).paths;
                            changed |= paths.effects.addAll(callee.effects);
                            for (var key : List.copyOf(callee.cells.keySet())) {
                                Var base = actual(target.owner(), call, key.base);
                                if (base != null && !key.field.isFinal())
                                    changed |= paths.add(heap, new Path(base, key.field));
                            }
                        }
                    } else if (copied(s) != null && s.getDef().orElse(null) instanceof Var dst) {
                        for (var key : List.copyOf(paths.cells.keySet()))
                            if (key.base == dst) changed |= paths.add(heap, new Path(copied(s), key.field));
                    }
                }
            }
        } while (changed);

        for (HeapPlan heap : plans.values()) {
            if (!heap.paths.cells.isEmpty()) heap.paths.prepare(heap, plans, pointers);
        }
        for (HeapPlan heap : plans.values()) heap.paths.effects.clear();
    }

    private void use(Stmt s, Var v) {
        uses.computeIfAbsent(s, ignored -> new LinkedHashSet<>()).add(v);
    }

    private void update(Stmt s, Var v, Var source, boolean weak) {
        updates.computeIfAbsent(s, ignored -> new ArrayList<>()).add(new Update(v, source, weak));
    }

    private void prepare(HeapPlan heap, Map<Instance, HeapPlan> plans, PointerAnalysis pointers) {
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
                for (var target : owner.calls.get(call).targets())
                    bind(heap, call, plans.get(target.owner()), pointers);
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

    private void bind(HeapPlan heap, Invoke call, HeapPlan target, PointerAnalysis pointers) {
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
        for (var e : callee.cells.entrySet()) {
            Path path = e.getKey();
            Var base = actual(target.owner, call, path.base);
            if (base == null || base.isConst()) continue;
            Var arg = cells.get(new Path(base, path.field));
            if (arg == null) continue;
            Var formal = e.getValue();
            callee.imports.add(formal);
            use(call, arg);
            // A reassigned Java parameter need not still name the original
            // object. Import its entry facts but never write that path back.
            boolean output = base != call.getResult() && !target.reassigned.contains(path.base)
                    && clobbers.getOrDefault(call, Set.of()).contains(arg);
            if (output) {
                callee.snapshots.add(formal);
                for (Stmt s : target.owner.cfg.getIR()) if (s instanceof Return) callee.use(s, formal);
            }
            arguments.computeIfAbsent(call, ignored -> new ArrayList<>())
                    .add(new Argument(target.owner, arg, formal, output));
        }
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
