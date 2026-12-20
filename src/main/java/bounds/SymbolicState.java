package bounds;

import org.sosy_lab.java_smt.api.ArrayFormula;
import org.sosy_lab.java_smt.api.BitvectorFormula;
import org.sosy_lab.java_smt.api.BooleanFormula;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ReferenceType;

import java.util.*;

import static bounds.PointerAnalysis.Instance;

/** B2-style path state. References have identity, including two executions
 * of the same allocation site. All shared heap values are immutable. */
final class SymbolicState {
    static final class Unsupported extends RuntimeException {
        Unsupported(String reason) { super(reason); }
    }

    sealed interface Value {}
    record IntValue(BitvectorFormula formula) implements Value {}

    static final class Ref implements Value {
        static final Ref NULL = new Ref(null);
        final ReferenceType type;
        // Reads of a copy still depend on the original symbolic input.
        final Ref origin;
        Ref(ReferenceType type) { this(type, null); }
        Ref(ReferenceType type, Ref source) {
            this.type = type;
            origin = source == null ? this : source.origin;
        }
    }

    record Field(Ref base, JField declaration) {}
    record ArrayObject(BitvectorFormula length,
                       ArrayFormula<BitvectorFormula, BitvectorFormula> contents,
                       RefStore stores) {}
    record RefStore(BitvectorFormula index, Ref value, RefStore previous) {}
    record Read(Ref array, BitvectorFormula index) {}
    record Construction(Ref object, JMethod constructor, List<Value> arguments) {}
    record MethodBody(CFG<Stmt> cfg, Set<CFGEdge<Stmt>> backEdges) {}

    static final class Frame {
        final MethodBody body;
        final Instance owner; // null for implicit initialization / argument preparation
        final Invoke callSite;
        final Var returnTarget;
        final Map<Var, Value> env = new HashMap<>();
        int backEdgeCount;
        Stmt pc;

        Frame(MethodBody body, Instance owner, Invoke callSite) {
            this.body = body;
            this.owner = owner;
            this.callSite = callSite;
            returnTarget = callSite == null ? null : callSite.getResult();
            pc = body.cfg().getEntry();
        }

        JMethod method() { return body.cfg().getIR().getMethod(); }

        Frame copy() {
            var copy = new Frame(body, owner, callSite);
            copy.pc = pc;
            copy.env.putAll(env);
            copy.backEdgeCount = backEdgeCount;
            return copy;
        }
    }

    final List<Frame> stack = new ArrayList<>();
    final Map<Ref, ArrayObject> heap = new HashMap<>();
    final Map<Field, Value> fields = new HashMap<>();
    final Set<JClass> initialized = new HashSet<>();
    final List<Read> reads = new ArrayList<>();
    // Preserve the initial expressions independently of later stores/rebindings.
    final List<Value> inputs = new ArrayList<>();
    final Map<Ref, ArrayObject> original = new LinkedHashMap<>();
    final List<Construction> constructions = new ArrayList<>();
    BooleanFormula pathCondition;

    SymbolicState(BooleanFormula pathCondition) { this.pathCondition = pathCondition; }
    Frame top() { return stack.get(stack.size() - 1); }

    Ref allocate(ReferenceType type, ArrayObject array) {
        var ref = new Ref(type);
        heap.put(ref, array);
        return ref;
    }

    SymbolicState copy() {
        var copy = new SymbolicState(pathCondition);
        stack.forEach(frame -> copy.stack.add(frame.copy()));
        copy.heap.putAll(heap);
        copy.fields.putAll(fields);
        copy.initialized.addAll(initialized);
        copy.reads.addAll(reads);
        copy.inputs.addAll(inputs);
        copy.original.putAll(original);
        copy.constructions.addAll(constructions);
        return copy;
    }
}
