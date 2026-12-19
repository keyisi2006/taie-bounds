package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.ArrayType;

import java.util.*;

/** A final array field can have a fixed length even if its contents change. */
final class FixedArrays {
    private final Map<JField, Integer> lengths = new HashMap<>();
    private final Set<LoadField> early = new HashSet<>();

    FixedArrays(Collection<CFG<Stmt>> cfgs, JavaModel model) {
        for (var cfg : cfgs) {
            var method = cfg.getIR().getMethod();
            if (!method.isStaticInitializer()) continue;
            Map<JField, List<StoreField>> stores = new HashMap<>();
            for (Stmt s : cfg.getIR()) {
                if (!(s instanceof StoreField st) || !st.isStatic()) continue;
                JField field = st.getFieldRef().resolveNullable();
                if (field != null && field.getDeclaringClass() == method.getDeclaringClass()
                        && field.isFinal() && field.getType() instanceof ArrayType)
                    stores.computeIfAbsent(field, ignored -> new ArrayList<>()).add(st);
            }
            stores.forEach((field, writes) -> {
                if (writes.size() != 1) return;
                var store = writes.get(0);
                Integer n = length(cfg, store, model);
                if (n != null && n >= 0 && initialized(cfg, store)) lengths.put(field, n);
            });
        }
    }

    // Only the length of a non-null array is known. A recursive read during
    // initialization may see null, so this fact must never imply non-nullness.
    Integer length(LoadField load) {
        if (lengths.isEmpty() || !load.isStatic() || early.contains(load)) return null;
        return lengths.get(load.getFieldRef().resolveNullable());
    }

    private static Integer length(CFG<Stmt> cfg, StoreField store, JavaModel model) {
        Stmt def = definition(cfg, store, store.getRValue());
        if (def instanceof Invoke call) return valuesLength(call, model);
        if (!(def instanceof New alloc)) return null;
        Var size;
        if (alloc.getRValue() instanceof NewArray a) size = a.getLength();
        else if (alloc.getRValue() instanceof NewMultiArray a) size = a.getLength(0);
        else return null;
        if (size.isConst()) return Dimensions.constant(size);
        Stmt source = definition(cfg, alloc, size);
        if (source instanceof Unary u && u.getRValue() instanceof ArrayLengthExp len
                && definition(cfg, u, len.getBase()) instanceof Invoke call)
            return valuesLength(call, model);
        return null;
    }

    private static Integer valuesLength(Invoke call, JavaModel model) {
        var range = model.enumResult(call);
        return call.isStatic() && range != null ? (int) range.low() : null;
    }

    // Stay on a single predecessor chain. Array literal element stores
    // between the allocation and putstatic do not redefine the reference.
    private static Stmt definition(CFG<Stmt> cfg, Stmt use, Var v) {
        var seen = new HashSet<Stmt>();
        while (seen.add(use) && !(use instanceof Catch)) {
            var preds = cfg.getPredsOf(use);
            if (preds.size() != 1) break;
            use = preds.iterator().next();
            if (use.getDef().orElse(null) == v) {
                if (use instanceof Copy copy) v = copy.getRValue();
                else return use;
            }
        }
        return null;
    }

    // Check dominance even for handlers, which have no incoming edges in
    // our normal CFG. No normal return may bypass the unique assignment.
    private boolean initialized(CFG<Stmt> cfg, StoreField store) {
        var seen = new HashSet<Stmt>();
        var todo = new ArrayDeque<Stmt>();
        todo.add(cfg.getEntry());
        while (!todo.isEmpty()) {
            Stmt s = todo.removeFirst();
            if (!seen.add(s)) continue;
            if (s instanceof Return) return false;
            if (s instanceof LoadField load && load.isStatic()
                    && load.getFieldRef().resolveNullable() == store.getFieldRef().resolveNullable())
                early.add(load);
            for (var e : cfg.getIR().getExceptionEntries()) {
                if (e.start().getIndex() <= s.getIndex() && s.getIndex() < e.end().getIndex())
                    todo.add(e.handler());
            }
            if (s != store) todo.addAll(cfg.getSuccsOf(s));
        }
        return seen.contains(store);
    }
}
