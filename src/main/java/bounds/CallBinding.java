package bounds;

import pascal.taie.ir.IR;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Return;
import pascal.taie.language.type.ArrayType;

import java.util.ArrayList;
import java.util.List;

import static bounds.Octagon.Binding;

/** Numeric call boundary for one caller site and one possible target. */
final class CallBinding {
    private final List<Binding> inputs = new ArrayList<>();
    private final List<Binding> outputs = new ArrayList<>();
    private final Var result;
    private final Var saved;

    CallBinding(Dimensions caller, Invoke site, IR target, Dimensions callee) {
        result = site.getResult();
        List<Var> args = site.getInvokeExp().getArgs();
        saved = result != null && args.contains(result) ? caller.savedArgument : null;
        for (int i = 0; i < args.size(); i++) {
            Var actual = args.get(i), formal = target.getParam(i);
            if (!compatible(actual, formal)) continue;
            inputs.add(new Binding(actual, formal));
            // Java parameters are passed by value. Only the original input may be
            // related back to a caller variable after the formal has been assigned.
            outputs.add(new Binding(callee.snapshots.getOrDefault(formal, formal),
                    actual == result ? saved : actual));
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
        Octagon state = before;
        if (saved != null) state = state.assign(saved, state.range(result), result, 1, 0);
        if (result != null) state = state.forget(result);
        List<Binding> bindings = outputs;
        if (result != null && ret.getValue() != null && compatible(ret.getValue(), result)) {
            bindings = new ArrayList<>(outputs);
            bindings.add(new Binding(ret.getValue(), result));
        }
        // Preserve the caller's other locals, including facts involving the old
        // value of x in x = f(x). Join different exits only after this projection.
        state = state.importFacts(exit, bindings);
        return saved != null && state != null ? state.forget(saved) : state;
    }
}
