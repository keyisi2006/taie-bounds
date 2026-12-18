package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ClassType;
import pascal.taie.language.type.IntType;

import java.util.*;

/**
 * Method-local names for direct int fields and array lengths. A Base denotes one
 * object per execution at a program point, not one object for the whole program.
 * Copies share a name. Losing the identity at a join must never create a strong update.
 */
final class Fields {
    // For an input, ref is its original formal (including this). Otherwise site
    // is the most recent execution of a new or a reference-returning invocation.
    record Base(Var ref, Stmt site) {
        boolean input() { return ref != null && site == null; }
        boolean fresh() { return site instanceof New; }
    }
    static final Base UNKNOWN = new Base(null, null);

    // A null base is reserved for static fields, keyed by the resolved declaration.
    record Key(Base base, JField field) {
        boolean shared() { return base == null || base.input(); }

        boolean overlaps(Key other) {
            if (field != other.field) return false;
            if (Objects.equals(base, other.base)) return true;
            if (base == null || other.base == null) return false;
            // Parameters can alias one another. Results could alias any object.
            if (base == UNKNOWN || other.base == UNKNOWN
                    || base.site instanceof Invoke || other.base.site instanceof Invoke) return true;
            return !base.fresh() && !other.base.fresh();
        }
    }

    final IR ir;
    final boolean enabled;
    final Map<Key, Var> cells = new LinkedHashMap<>();
    final Set<Key> writes = new LinkedHashSet<>();
    final List<Return> returns = new ArrayList<>();
    final Map<FieldStmt<?, ?>, Key> accesses = new LinkedHashMap<>();
    private final Map<Stmt, Map<Var, Base>> refs = new HashMap<>();
    private final Map<Stmt, Base> created = new HashMap<>();
    private final Set<Stmt> implicitInitializers = new HashSet<>();

    Fields(CFG<Stmt> cfg, boolean enabled) {
        this.ir = cfg.getIR();
        this.enabled = enabled;
        if (!enabled) return;
        findBases(cfg);
        for (Stmt s : ir) {
            if (s instanceof Return r && r.getValue() != null) returns.add(r);
            if (!(s instanceof FieldStmt<?, ?> access)) continue;
            JField field = access.getFieldRef().resolveNullable();
            if (field == null || !(field.getType() == IntType.INT || field.getType() instanceof ArrayType))
                continue;
            Base base = access.getFieldAccess() instanceof InstanceFieldAccess a
                    ? base(s, a.getBase()) : null;
            Key key = new Key(base, field);
            accesses.put(access, key);
            track(key, s instanceof StoreField);
        }
    }

    Base base(Stmt s, Var v) { return refs.getOrDefault(s, Map.of()).getOrDefault(v, UNKNOWN); }

    /** A foreign class initializer can modify unrelated state before the
     * triggering instruction, even when the invoked method itself is empty. */
    Octagon before(Stmt s, Octagon in) {
        return in != null && implicitInitializers.contains(s) ? in.havoc() : in;
    }

    private JClass activeUse(Stmt s) {
        if (s instanceof New n && n.getRValue() instanceof NewInstance a)
            return a.getType().getJClass();
        if (s instanceof Invoke call && call.isStatic()) {
            var method = call.getMethodRef().resolveNullable();
            if (method != null) return method.getDeclaringClass();
            implicitInitializers.add(s);
        }
        if (s instanceof FieldStmt<?, ?> access && access.isStatic()) {
            var field = access.getFieldRef().resolveNullable();
            if (field != null) return field.getDeclaringClass();
            implicitInitializers.add(s);
        }
        return null;
    }

    private static boolean hasInitializer(JClass c, Set<JClass> seen) {
        if (c == null || !seen.add(c)) return false;
        if (c.getClinit() != null || hasInitializer(c.getSuperClass(), seen)) return true;
        return c.getInterfaces().stream().anyMatch(i -> hasInitializer(i, seen));
    }

    private void findBases(CFG<Stmt> cfg) {
        Map<Var, Base> incoming = new HashMap<>();
        if (ir.getThis() != null) incoming.put(ir.getThis(), new Base(ir.getThis(), null));
        for (Var p : ir.getParams()) {
            if (p.getType() instanceof ClassType) incoming.put(p, new Base(p, null));
        }
        // Intersect both object identities and definitely initialized classes at joins.
        Map<Stmt, Set<JClass>> initialized = new HashMap<>();
        initialized.put(cfg.getEntry(), new HashSet<>());
        Deque<Stmt> work = new ArrayDeque<>();
        refs.put(cfg.getEntry(), incoming);
        work.add(cfg.getEntry());
        ir.getExceptionEntries().forEach(e -> {
            refs.put(e.handler(), new HashMap<>());
            initialized.put(e.handler(), new HashSet<>());
            work.add(e.handler());
        });
        while (!work.isEmpty()) {
            Stmt s = work.removeFirst();
            Map<Var, Base> out = new HashMap<>(refs.get(s));
            var ready = new HashSet<>(initialized.get(s));
            var c = activeUse(s);
            if (c != null && c != ir.getMethod().getDeclaringClass()
                    && ready.add(c) && hasInitializer(c, new HashSet<>()))
                implicitInitializers.add(s);
            if (s.getDef().orElse(null) instanceof Var v && v.getType() instanceof ClassType) {
                out.remove(v);
                if (s instanceof New || s instanceof Invoke) {
                    Base b = created.computeIfAbsent(s, ignored -> new Base(v, s));
                    // Re-executing this site in a loop retires aliases of its old result.
                    out.values().removeIf(b::equals);
                    out.put(v, b);
                } else {
                    Var src = s instanceof Copy copy ? copy.getRValue()
                            : s instanceof Cast cast ? cast.getRValue().getValue() : null;
                    if (src != null && base(s, src) != UNKNOWN) out.put(v, base(s, src));
                }
            }
            for (Stmt succ : cfg.getSuccsOf(s)) {
                var prior = refs.get(succ);
                if (prior == null) {
                    refs.put(succ, new HashMap<>(out));
                    initialized.put(succ, new HashSet<>(ready));
                    work.addLast(succ);
                } else {
                    boolean changed = prior.entrySet().retainAll(out.entrySet());
                    changed |= initialized.get(succ).retainAll(ready);
                    if (changed) work.addLast(succ);
                }
            }
        }
    }

    private boolean track(Key key, boolean write) {
        boolean changed = write && writes.add(key);
        if (key.base == UNKNOWN || cells.containsKey(key)) return changed;
        int id = ir.getVars().size() + cells.size();
        cells.put(key, new Var(ir.getMethod(), "@field" + id + "_" + key.field.getName(),
                key.field.getType(), id));
        return true;
    }

    static Var actual(IR target, Invoke call, Var formal) {
        if (formal == target.getThis()) return ((InvokeInstanceExp) call.getInvokeExp()).getBase();
        return call.getInvokeExp().getArg(target.getParams().indexOf(formal));
    }

    /** Rename a callee input field to the corresponding caller object. */
    Key map(Invoke call, Fields target, Key key) {
        if (key.base == null) return key;
        if (!key.base.input()) return new Key(UNKNOWN, key.field);
        Var arg = actual(target.ir, call, key.base.ref);
        return new Key(base(call, arg), key.field);
    }

    boolean modified(Key key) {
        return writes.stream().anyMatch(key::overlaps);
    }

    // Export reads and writes through arbitrarily many forwarding wrappers.
    // Conversely, fields used on a factory's return value are needed at its exits.
    static void plan(Map<JMethod, Fields> methods, CallGraph graph) {
        if (graph == null) return;
        boolean changed;
        do {
            changed = false;
            for (Fields caller : methods.values()) {
                for (Stmt s : caller.ir) {
                    if (!(s instanceof Invoke call)) continue;
                    for (JMethod target : graph.targets(call).methods()) {
                        Fields callee = methods.get(target);
                        for (Key key : List.copyOf(callee.cells.keySet())) {
                            if (key.shared()) changed |= caller.track(caller.map(call, callee, key), false);
                        }
                        for (Key key : List.copyOf(callee.writes)) {
                            if (key.base == null || !key.base.fresh())
                                changed |= caller.track(caller.map(call, callee, key), true);
                        }
                        for (Key key : caller.returned(call)) {
                            for (Return r : callee.returns)
                                changed |= callee.track(callee.returnedAt(r, key), false);
                        }
                    }
                }
            }
        } while (changed);
    }

    List<Key> returned(Invoke call) {
        return cells.keySet().stream().filter(k -> k.base != null && k.base.site == call).toList();
    }

    Key returnedAt(Return ret, Key key) {
        return new Key(base(ret, ret.getValue()), key.field);
    }

    Octagon allocate(New site, Octagon in) {
        Octagon out = in;
        for (var e : cells.entrySet()) {
            if (e.getKey().base == null || e.getKey().base != created.get(site)) continue;
            Var value = e.getValue();
            // A newly allocated int is zero. A null array has no known usable length.
            out = value.getType() == IntType.INT
                    ? out.assign(value, new Octagon.Range(0, 0)) : out.forget(value);
        }
        return out;
    }

    Octagon store(StoreField store, Octagon in) {
        Key key = accesses.get(store);
        if (key == null) {
            // An unresolved numeric store may name a field we already track.
            return store.getFieldRef().resolveNullable() == null ? in.havoc() : in;
        }
        Var rhs = store.getRValue();
        Octagon out = in;
        for (var e : cells.entrySet()) {
            Key possible = e.getKey();
            if (!key.overlaps(possible)) continue;
            Var target = e.getValue();
            Octagon written = out.assign(target, out.range(rhs), rhs, 1, 0);
            out = key.equals(possible) ? written : out.join(written);
        }
        return out;
    }
}
