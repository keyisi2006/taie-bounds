package bounds;

import pascal.taie.World;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.proginfo.ExceptionEntry;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.type.*;

import java.util.*;

/**
 * Exceptional successors of the throwing instruction itself, separate from
 * normal CFG edges. Both solvers use the routes discovered by stage 1.
 */
final class ExceptionFlow {
    static boolean incompleteHierarchy(ClassType type) {
        for (var c = type.getJClass(); c != null; c = c.getSuperClass())
            if (c.isPhantom()) return true;
        return type.getJClass() == null;
    }

    // A concrete class, or an upper bound when the dynamic type is unknown.
    record Kind(ClassType type, boolean exact) {
        static Kind known(String name) {
            return new Kind(World.get().getTypeSystem().getClassType("java.lang." + name), true);
        }

        boolean possible(ClassType handler) {
            return incompleteHierarchy(type) || incompleteHierarchy(handler)
                    || covers(handler) || !exact && subtype(type, handler);
        }

        // An uncertain match must not hide a later catch or an escaping edge.
        boolean covers(ClassType handler) {
            if (handler.equals(type) || handler.getName().equals("java.lang.Throwable")) return true;
            return !incompleteHierarchy(type) && !incompleteHierarchy(handler) && subtype(handler, type);
        }

        private static boolean subtype(ClassType parent, ClassType child) {
            return World.get().getTypeSystem().isSubtype(parent, child);
        }
    }

    record Route(List<Catch> handlers, boolean escapes) {}

    private final List<ExceptionEntry> table;
    // Only build exceptional summaries that an enclosing call can consume.
    private final Set<ClassType> requested = new LinkedHashSet<>();
    private final Map<Stmt, Map<Kind, Route>> routes = new HashMap<>();
    private final Map<Stmt, Set<Kind>> local = new HashMap<>();
    private final Map<Stmt, Set<Catch>> caught = new HashMap<>();
    private final Set<Stmt> escaping = new LinkedHashSet<>();

    ExceptionFlow(List<ExceptionEntry> table) { this.table = table; }

    private static boolean protects(ExceptionEntry e, Stmt s) {
        return e.start().getIndex() <= s.getIndex() && s.getIndex() < e.end().getIndex();
    }

    boolean subscribe(ExceptionFlow caller, Invoke site) {
        boolean changed = requested.addAll(caller.requested);
        for (var e : caller.table)
            if (protects(e, site)) changed |= requested.add(e.catchType());
        return changed;
    }

    boolean needed() { return !table.isEmpty() || !requested.isEmpty(); }
    Set<Catch> handlers(Stmt s) { return caught.getOrDefault(s, Set.of()); }
    Set<Kind> local(Stmt s) { return local.getOrDefault(s, Set.of()); }
    Set<Stmt> escaping() { return escaping; }
    Route route(Stmt s, Kind kind) { return routes.getOrDefault(s, Map.of()).get(kind); }

    // A later caller can add a request for an already visited instruction.
    Route record(Stmt s, Kind kind, boolean direct) {
        var result = route(s, kind);
        if (result == null || !result.escapes()) {
            List<Catch> targets = new ArrayList<>();
            boolean covered = false;
            for (var e : table) {
                if (!protects(e, s) || !kind.possible(e.catchType())) continue;
                targets.add(e.handler());
                if (kind.covers(e.catchType())) {
                    covered = true;
                    break;
                }
            }
            boolean escapes = !covered && requested.stream().anyMatch(kind::possible);
            if (targets.isEmpty() && !escapes) return null;
            result = new Route(List.copyOf(targets), escapes);
            routes.computeIfAbsent(s, ignored -> new LinkedHashMap<>()).put(kind, result);
            if (escapes) escaping.add(s);
            if (!targets.isEmpty()) caught.computeIfAbsent(s, ignored -> new LinkedHashSet<>()).addAll(targets);
        }
        if (direct) local.computeIfAbsent(s, ignored -> new LinkedHashSet<>()).add(kind);
        return result;
    }

    static Kind any() {
        return new Kind(World.get().getTypeSystem().getClassType("java.lang.Throwable"), false);
    }

    static Var dereferenced(Stmt s) {
        var a = Dimensions.access(s);
        if (a != null) return a.getBase();
        if (s instanceof Unary u && u.getRValue() instanceof ArrayLengthExp len) return len.getBase();
        if (s instanceof FieldStmt<?, ?> f && f.getFieldAccess() instanceof InstanceFieldAccess field)
            return field.getBase();
        if (s instanceof Invoke call && call.getInvokeExp() instanceof InvokeInstanceExp e) return e.getBase();
        if (s instanceof Monitor monitor) return monitor.getObjectRef();
        return null;
    }

    // Implicit failures occur before a definition commits. Calls which throw
    // after entering a callee are handled via that callee's exceptional exit.
    static List<Kind> implicit(Stmt s, boolean barrier, JavaModel model) {
        List<Kind> kinds = new ArrayList<>();
        if (barrier) kinds.add(new Kind(World.get().getTypeSystem().getClassType("java.lang.Error"), false));
        var array = Dimensions.access(s);
        if (array != null) {
            kinds.add(Kind.known("ArrayIndexOutOfBoundsException"));
            if (s instanceof StoreArray && array.getType() instanceof ReferenceType)
                kinds.add(Kind.known("ArrayStoreException"));
        } else if (s instanceof FieldStmt<?, ?> f && JavaModel.resolvedField(f) == null) {
            kinds.add(any());
        } else if (s instanceof Monitor monitor) {
            if (monitor.isExit()) kinds.add(Kind.known("IllegalMonitorStateException"));
        } else if (s instanceof Binary b && b.getRValue() instanceof ArithmeticExp exp
                && (exp.getOperator() == ArithmeticExp.Op.DIV || exp.getOperator() == ArithmeticExp.Op.REM)
                && (exp.getType() == IntType.INT || exp.getType() == LongType.LONG)) {
            kinds.add(Kind.known("ArithmeticException"));
        } else if (s instanceof New n) {
            if (!(n.getRValue() instanceof NewInstance)) kinds.add(Kind.known("NegativeArraySizeException"));
            kinds.add(Kind.known("OutOfMemoryError"));
        } else if (s instanceof Cast c && c.getRValue().getCastType() instanceof ReferenceType) {
            kinds.add(Kind.known("ClassCastException"));
        }
        if (s instanceof Invoke call) {
            // A constant's constructor may call values() before $VALUES is set.
            boolean values = call.isStatic() && model.enumResult(call) != null;
            if (values) kinds.add(Kind.known("NullPointerException"));
            if (values || JavaModel.arrayClone(call) != null) kinds.add(Kind.known("OutOfMemoryError"));
        }
        return kinds;
    }
}
