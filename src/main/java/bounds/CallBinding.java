package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Return;
import pascal.taie.language.type.ArrayType;

import java.util.*;

import static bounds.Octagon.Binding;

/** Numeric call boundary for one caller site and one possible target. */
final class CallBinding {
    private final List<Binding> inputs = new ArrayList<>();
    private final List<Binding> beforeCall = new ArrayList<>();
    private final List<Binding> afterCall = new ArrayList<>();
    private final Set<Var> writes = new HashSet<>();
    private final Fields target;
    private final Map<Fields.Key, Var> returned = new LinkedHashMap<>();
    private final Var result;

    CallBinding(Dimensions caller, Invoke site, Dimensions callee) {
        target = callee.fields;
        result = site.getResult();
        if (result != null) writes.add(result);
        List<Var> args = site.getInvokeExp().getArgs();
        for (int i = 0; i < args.size(); i++) {
            Var actual = args.get(i), formal = target.ir.getParam(i);
            if (!compatible(actual, formal)) continue;
            inputs.add(new Binding(actual, formal));
            // Reassigned scalar and array parameters only constrain the original actual.
            beforeCall.add(new Binding(callee.snapshots.getOrDefault(formal, formal), actual));
        }
        Fields local = caller.fields;
        target.cells.forEach((key, formal) -> {
            if (!key.shared()) return;
            Var actual = local.cells.get(local.map(site, target, key));
            if (actual == null) return;
            inputs.add(new Binding(actual, formal));
            Var snapshot = callee.snapshots.get(formal);
            if (snapshot != null) beforeCall.add(new Binding(snapshot, actual));
            afterCall.add(new Binding(formal, actual));
        });
        for (var key : target.writes) {
            if (key.base() != null && key.base().fresh()) continue;
            var affected = local.map(site, target, key);
            // Invalidate even aliases that the callee does not name directly.
            local.cells.forEach((other, v) -> {
                if (other.overlaps(affected)) writes.add(v);
            });
        }
        for (var key : local.returned(site)) {
            Var cell = local.cells.get(key);
            returned.put(key, cell);
            writes.add(cell);
        }
    }

    private static boolean compatible(Var a, Var b) {
        return Dimensions.integer(a) && Dimensions.integer(b)
                || a.getType() instanceof ArrayType && b.getType() instanceof ArrayType;
    }

    Octagon arguments(Octagon before, Octagon initial) {
        return initial.importFacts(before, inputs);
    }

    Octagon resume(Octagon before, Return ret, Octagon exit) {
        List<Binding> post = afterCall;
        if (result != null && ret.getValue() != null) {
            post = new ArrayList<>(afterCall);
            if (compatible(ret.getValue(), result)) post.add(new Binding(ret.getValue(), result));
            for (var e : returned.entrySet()) {
                Var cell = target.cells.get(target.returnedAt(ret, e.getKey()));
                if (cell != null) post.add(new Binding(cell, e.getValue()));
            }
        }
        return before.resume(exit, beforeCall, post, writes);
    }
}
