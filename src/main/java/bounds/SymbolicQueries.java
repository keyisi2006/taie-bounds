package bounds;

import org.sosy_lab.java_smt.api.*;

import java.util.StringJoiner;

import static bounds.Bitvectors.signed;
import static bounds.SmtRefinement.ModelInput;
import static bounds.SymbolicState.*;

/** Path feasibility and violation queries share a prover, but never leak an
 * assumption (including a preference for a readable model) to sibling paths. */
final class SymbolicQueries {
    private final ProverEnvironment prover;
    private final Bitvectors v;
    private final SymbolicInputs inputs;

    SymbolicQueries(ProverEnvironment prover, Bitvectors v, SymbolicInputs inputs) {
        this.prover = prover;
        this.v = v;
        this.inputs = inputs;
    }

    boolean assume(SymbolicState state, BooleanFormula guard) throws SolverException, InterruptedException {
        if (v.bool.isTrue(guard)) return true;
        if (v.bool.isFalse(guard)) return false;
        state.pathCondition = v.bool.and(state.pathCondition, guard);
        prover.push(state.pathCondition);
        try {
            return !prover.isUnsat();
        } finally {
            prover.pop();
        }
    }

    ModelInput violation(SymbolicState state, BooleanFormula ok, BitvectorFormula index,
                         BitvectorFormula length) throws SolverException, InterruptedException {
        if (v.bool.isTrue(ok)) return null;
        prover.push(v.bool.and(state.pathCondition, v.bool.not(ok)));
        try {
            if (prover.isUnsat()) return null;
            // First solve the unrestricted query. Only then try to shorten
            // a long counterexample. Failure here leaves the first model valid.
            try (var model = prover.getModel()) {
                boolean large = state.heap.values().stream().anyMatch(a -> signed(model, a.length()) > 16);
                if (large) {
                    var shortArrays = v.bool.makeTrue();
                    for (var array : state.heap.values()) {
                        shortArrays = v.bool.and(shortArrays, v.ints.lessOrEquals(array.length(), v.bv(16), true));
                    }
                    prover.push(shortArrays);
                    try {
                        if (!prover.isUnsat()) {
                            try (var small = prover.getModel()) {
                                return witness(state, small, index, length);
                            }
                        }
                    } finally {
                        prover.pop();
                    }
                }
                return witness(state, model, index, length);
            }
        } finally {
            prover.pop();
        }
    }

    private ModelInput witness(SymbolicState state, Model model, BitvectorFormula index, BitvectorFormula length) {
        StringJoiner stack = new StringJoiner(" -> ");
        for (int i = 0; i < state.stack.size(); i++) {
            var frame = state.stack.get(i);
            var site = i + 1 < state.stack.size() ? state.stack.get(i + 1).callSite : frame.pc;
            var method = frame.method();
            stack.add(method.getDeclaringClass().getName() + "." + method.getName()
                    + (site == null ? "" : ":" + site.getLineNumber() + "@" + site.getIndex()));
        }
        return new ModelInput(state.stack.get(0).method().getSignature(),
                inputs.format(state, model), signed(model, index), signed(model, length), stack.toString());
    }
}
