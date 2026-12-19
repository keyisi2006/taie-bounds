package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Return;
import pascal.taie.language.type.ArrayType;

import java.util.*;

import static bounds.Octagon.Binding;

/** Project numeric facts across one stage-1 edge. Both endpoints refer to
 * the same allocation sites, even through arbitrary reference-field chains. */
final class CallBinding {
    private final List<Binding> inputs = new ArrayList<>();
    private final List<Binding> beforeCall = new ArrayList<>();
    private final List<Binding> afterCall = new ArrayList<>();
    private final Set<Var> writes = new HashSet<>();
    private final Var result;

    CallBinding(Dimensions caller, Invoke site, Dimensions callee, PointerAnalysis.Target edge) {
        result = site.getResult();
        if (result != null) writes.add(result);
        var ir = callee.heap.owner.cfg.getIR();
        List<Var> args = site.getInvokeExp().getArgs();
        for (int i = 0; i < args.size(); i++) {
            Var actual = args.get(i), formal = ir.getParam(i);
            if (!compatible(actual, formal)) continue;
            inputs.add(new Binding(actual, formal));
            beforeCall.add(new Binding(callee.snapshots.getOrDefault(formal, formal), actual));
        }
        var paths = caller.heap.paths;
        writes.addAll(paths.clobbers.getOrDefault(site, Set.of()));
        for (var update : paths.updates.getOrDefault(site, List.of())) writes.add(update.target());
        for (var binding : paths.arguments.getOrDefault(site, List.of())) {
            if (binding.callee() != edge.owner()) continue;
            Var arg = binding.actual(), field = binding.formal();
            inputs.add(new Binding(arg, field));
            if (binding.output()) {
                beforeCall.add(new Binding(callee.snapshots.get(field), arg));
                afterCall.add(new Binding(field, arg));
            }
        }
        caller.heap.cells.forEach((loc, local) -> {
            if (!callee.heap.carries(edge, loc)) return;
            if (callee.heap.writes.contains(loc)) writes.add(local);
            Var field = callee.heap.cells.get(loc);
            if (field == null) return;
            if (edge.input(loc)) {
                inputs.add(new Binding(local, field));
                Var snapshot = callee.snapshots.get(field);
                if (snapshot != null) beforeCall.add(new Binding(snapshot, local));
            }
            afterCall.add(new Binding(field, local));
        });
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
        if (result != null && ret.getValue() != null && compatible(ret.getValue(), result)) {
            post = new ArrayList<>(afterCall);
            post.add(new Binding(ret.getValue(), result));
        }
        return before.resume(exit, beforeCall, post, writes);
    }
}
