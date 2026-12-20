package bounds;

import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.*;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.*;

import java.util.*;

import static bounds.PointerAnalysis.Instance;
import static bounds.SmtRefinement.*;
import static bounds.SymbolicState.*;

/** B2's bounded, path-sensitive interpreter, directed at a single unresolved
 * access. An execution ends at the first uncaught exception, not at a normal
 * return after the access. Each dynamic invocation owns its back-edge budget. */
final class SymbolicExecutor {
    private final SymbolicProgram program;
    private final SymbolicProgram.Goal goal;
    private final Limits limits;
    private final ShutdownNotifier shutdown;
    private final Bitvectors v;
    private final SymbolicInputs inputs;
    private final SymbolicQueries queries;
    private final Deque<SymbolicState> pending = new ArrayDeque<>();
    private String incomplete;
    private boolean checked;
    private ModelInput witness;

    SymbolicExecutor(SymbolicProgram program, SymbolicProgram.Goal goal, Limits limits,
                     FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown) {
        this.program = program;
        this.goal = goal;
        this.limits = limits;
        this.shutdown = shutdown;
        v = new Bitvectors(formulas);
        inputs = new SymbolicInputs(program, v, this::cut);
        queries = new SymbolicQueries(prover, v, inputs);
    }

    Outcome solve() throws SolverException, InterruptedException {
        int steps = 0;
        for (Instance root : goal.roots) {
            shutdown.shutdownIfNecessary();
            try {
                pending.addAll(inputs.start(root));
            } catch (Unsupported u) {
                cut(u.getMessage());
            }
            while (!pending.isEmpty()) {
                shutdown.shutdownIfNecessary();
                var state = pending.removeFirst();
                if (!goal.needed(state)) continue;
                if (++steps > limits.steps()) return Outcome.unknown("step-limit");
                try {
                    step(state);
                } catch (Unsupported u) {
                    cut(u.getMessage());
                }
                if (witness != null) return Outcome.unsafe(witness);
            }
        }
        if (incomplete != null) return Outcome.unknown(incomplete);
        return checked ? Outcome.safe() : Outcome.unknown("no-path");
    }

    private void cut(String reason) {
        if (incomplete == null) incomplete = reason;
    }

    private void step(SymbolicState state) throws SolverException, InterruptedException {
        Frame frame = state.top();
        Stmt stmt = frame.pc;
        if (stmt == frame.body.cfg().getEntry()) {
            if (frame.callSite == null && initialize(state, frame.method().getDeclaringClass())) return;
        } else if (stmt instanceof Return ret) {
            Value value = ret.getValue() == null ? null : read(frame, ret.getValue());
            state.stack.remove(state.stack.size() - 1);
            if (!state.stack.isEmpty()) {
                if (frame.returnTarget != null) {
                    if (value == null) throw new Unsupported("return");
                    state.top().env.put(frame.returnTarget, value);
                }
                // The caller's pc already points past the invoke.
                pending.addLast(state);
            }
            return;
        } else if (stmt instanceof Invoke call) {
            invoke(state, call);
            return;
        } else if (stmt instanceof Throw thrown) {
            var ref = readRef(frame, thrown.getExceptionRef());
            raise(state, ref == Ref.NULL ? exception("NullPointerException") : ref);
            return;
        } else if (stmt instanceof New alloc) {
            if (alloc.getRValue() instanceof NewArray array) {
                var length = readInt(frame, array.getLength());
                if (!normal(state, v.ints.greaterOrEquals(length, v.bv(0), true), "NegativeArraySizeException"))
                    return;
                checkAllocation(state);
                var zeros = v.arrays.makeArray(Bitvectors.BV, Bitvectors.BV, v.bv(0));
                frame.env.put(alloc.getLValue(), state.allocate(array.getType(), new ArrayObject(length, zeros, null)));
            } else if (alloc.getRValue() instanceof NewInstance object) {
                if (initialize(state, object.getType().getJClass())) return;
                checkAllocation(state);
                frame.env.put(alloc.getLValue(), new Ref(object.getType()));
            } else throw new Unsupported("multi-array");
        } else if (Dimensions.access(stmt) != null) {
            if (!access(state, Dimensions.access(stmt))) return;
        } else if (stmt instanceof FieldStmt<?, ?> op) {
            if (!field(state, op)) return;
        } else if (stmt instanceof AssignStmt<?, ?> assign && assign.getLValue() instanceof Var var) {
            Value value = evaluate(state, assign.getRValue());
            if (value == null) return; // exceptional path
            frame.env.put(var, value);
        } else if (!(stmt instanceof Nop || stmt instanceof Goto || stmt instanceof If
                || stmt instanceof SwitchStmt || stmt instanceof Catch)) {
            throw new Unsupported("statement");
        }
        followEdges(state);
    }

    /** Check before the load/store. In particular no condition from a later
     * return, nor a store into an out-of-bounds slot, enters the witness. */
    private boolean access(SymbolicState state, ArrayAccess access) throws SolverException, InterruptedException {
        Frame frame = state.top();
        Ref ref = readRef(frame, access.getBase());
        if (!nonNull(state, ref)) return false;
        var array = array(state, ref);
        var index = readInt(frame, access.getIndex());
        var ok = v.inBounds(array, index);
        if (goal.matches(frame)) {
            checked = true;
            witness = queries.violation(state, ok, index, array.length());
            if (witness != null) return false;
        }
        if (!normal(state, ok, "ArrayIndexOutOfBoundsException")) return false;
        Type element = ((ArrayType) ref.type).elementType();
        if (frame.pc instanceof LoadArray load) {
            if (element instanceof ReferenceType) {
                loadReference(state, load, ref, array, index);
                return false;
            }
            if (state.original.containsKey(ref.origin)) state.reads.add(new Read(ref.origin, index));
            var value = v.arrays.select(array.contents(), index);
            frame.env.put(load.getLValue(), new IntValue(v.narrow(value, element)));
        } else {
            Var value = ((StoreArray) frame.pc).getRValue();
            if (element instanceof ReferenceType) {
                var stored = readRef(frame, value);
                if (stored != Ref.NULL && !subtype(element, stored)) {
                    raise(state, exception("ArrayStoreException"));
                    return false;
                }
                var stores = new RefStore(index, stored, array.stores());
                state.heap.put(ref, new ArrayObject(array.length(), null, stores));
            } else {
                var updated = v.arrays.store(array.contents(), index, v.narrow(readInt(frame, value), element));
                state.heap.put(ref, new ArrayObject(array.length(), updated, null));
            }
        }
        return true;
    }

    // The last matching store wins. Split on index equality instead of
    // merging object identities from two infeasible alias alternatives.
    private void loadReference(SymbolicState state, LoadArray load, Ref ref, ArrayObject array,
                               BitvectorFormula index) throws SolverException, InterruptedException {
        for (var store = array.stores(); store != null; store = store.previous()) {
            var match = v.ints.equal(store.index(), index);
            var found = state.copy();
            if (queries.assume(found, match)) {
                found.top().env.put(load.getLValue(), store.value());
                followEdges(found);
            }
            if (!queries.assume(state, v.bool.not(match))) return;
        }
        if (state.original.containsKey(ref.origin)) throw new Unsupported("reference-array-load");
        state.top().env.put(load.getLValue(), Ref.NULL);
        followEdges(state);
    }

    private static ArrayObject array(SymbolicState state, Ref ref) {
        var array = state.heap.get(ref);
        if (array == null) throw new Unsupported("missing-array");
        return array;
    }

    private boolean field(SymbolicState state, FieldStmt<?, ?> op) {
        var field = JavaModel.resolvedField(op);
        if (field == null || !field.getDeclaringClass().isApplication()) throw new Unsupported("field");
        Ref base = null;
        if (op.isStatic()) {
            if (initialize(state, field.getDeclaringClass())) return false;
        } else {
            base = readRef(state.top(), ((InstanceFieldAccess) op.getFieldAccess()).getBase());
            if (!nonNull(state, base)) return false;
        }
        Field key = new Field(base, field);
        Type type = field.getType();
        if (op instanceof LoadField load) {
            Value value = state.fields.get(key);
            if (value == null) {
                // A fresh run starts with Java defaults. An arbitrary entry
                // may also observe earlier writes, so this is a witness only.
                if (op.isStatic() && !field.isFinal()) cut("static-input");
                if (op.isStatic() && field.getConstantValue() != null) {
                    value = literal(field.getConstantValue());
                } else {
                    value = type instanceof ReferenceType ? Ref.NULL : new IntValue(v.bv(0));
                }
            }
            state.top().env.put(load.getLValue(), v.convert(value, type));
        } else {
            var value = read(state.top(), ((StoreField) op).getRValue());
            state.fields.put(key, v.convert(value, type));
        }
        return true;
    }

    /** On an active use, run the initializer first, then retry the same pc.
     * Mark it before executing its body to handle accesses to its own fields. */
    private boolean initialize(SymbolicState state, JClass cls) {
        if (cls == null || cls.isPhantom()) throw new Unsupported("missing-class");
        if (state.initialized.contains(cls) || cls.getName().equals("java.lang.Object")) return false;
        if (!cls.isApplication()) {
            if (simpleException(cls.getName())) return false;
            throw new Unsupported("library-initializer");
        }
        if (!cls.isInterface() && cls.getSuperClass() != null && initialize(state, cls.getSuperClass()))
            return true;
        if (!cls.isInterface() && !cls.getInterfaces().isEmpty())
            checkInterfaces(cls, new HashSet<>());
        state.initialized.add(cls);
        JMethod init = cls.getClinit();
        if (init == null) return false;
        // Initializer order is fixed to a fresh invocation for finding models.
        cut("class-initializer");
        if (init == state.top().method()) return false;
        state.stack.add(new Frame(program.body(init), null, null));
        pending.addLast(state);
        return true;
    }

    // A class can initialize indirect superinterfaces declaring default
    // methods. Conservatively stop if any ancestor may have side effects.
    private static void checkInterfaces(JClass cls, Set<JClass> seen) {
        for (JClass iface : cls.getInterfaces()) {
            if (!seen.add(iface)) continue;
            if (iface.isPhantom() || !iface.isApplication() || iface.getClinit() != null)
                throw new Unsupported("interface-initializer");
            checkInterfaces(iface, seen);
        }
    }

    // We cannot predict resource exhaustion. Keep the successful path for
    // witnesses, but do not prove safety when allocation failure can be caught.
    private void checkAllocation(SymbolicState state) {
        Stmt site = state.top().pc;
        for (int i = state.stack.size() - 1; i >= 0 && site != null; i--) {
            Frame frame = state.stack.get(i);
            for (var entry : frame.body.cfg().getIR().getExceptionEntries()) {
                if (entry.start().getIndex() <= site.getIndex() && site.getIndex() < entry.end().getIndex()
                        && ExceptionFlow.Kind.known("OutOfMemoryError").possible(entry.catchType())) {
                    cut("oom-handler");
                    return;
                }
            }
            site = frame.callSite;
        }
    }

    private void invoke(SymbolicState state, Invoke call) throws SolverException, InterruptedException {
        if (call.isDynamic()) throw new Unsupported("dynamic-call");
        Frame caller = state.top();
        Ref receiver = null;
        if (call.getInvokeExp() instanceof InvokeInstanceExp expression) {
            receiver = readRef(caller, expression.getBase());
            if (!nonNull(state, receiver)) return;
        }
        if (JavaModel.arrayClone(call) != null) {
            checkAllocation(state);
            // ArrayObject is immutable. A new identity shares the snapshot
            // until a store replaces one heap entry. Elements stay aliased.
            if (call.getResult() != null) {
                var clone = new Ref(receiver.type, receiver);
                state.heap.put(clone, array(state, receiver));
                caller.env.put(call.getResult(), clone);
            }
            followEdges(state);
            return;
        }
        if (PointerAnalysis.objectConstructor(call) || libraryCall(caller, call)) {
            followEdges(state);
            return;
        }
        var target = call.isStatic() || call.isSpecial() ? call.getMethodRef().resolveNullable()
                : World.get().getClassHierarchy().dispatch(receiver.type, call.getMethodRef());
        if (target == null || target.isNative() || target.isAbstract() || !target.getDeclaringClass().isApplication())
            throw new Unsupported("opaque-call");
        if (call.isStatic() && initialize(state, target.getDeclaringClass())) return;
        if (state.stack.stream().filter(f -> f.callSite != null).count() >= limits.depth()) {
            cut("depth-limit");
            return;
        }
        Instance owner = null;
        if (caller.owner != null) {
            var calls = caller.owner.calls.get(call);
            if (calls != null) {
                for (var edge : calls.targets()) {
                    if (edge.owner().cfg.getIR().getMethod() == target) {
                        owner = edge.owner();
                        break;
                    }
                }
            }
            if (owner == null) throw new Unsupported("call-context");
        }
        var callee = new Frame(program.body(target), owner, call);
        var ir = callee.body.cfg().getIR();
        if (receiver != null) callee.env.put(ir.getThis(), receiver);
        // Read all arguments in the caller before creating the continuation.
        for (int i = 0; i < ir.getParams().size(); i++) {
            callee.env.put(ir.getParam(i), read(caller, call.getInvokeExp().getArg(i)));
        }
        var continuations = caller.body.cfg().getOutEdgesOf(call).stream()
                .filter(edge -> !edge.isExceptional()).toList();
        if (continuations.size() != 1) throw new Unsupported("continuation");
        if (!move(caller, continuations.get(0))) return;
        state.stack.add(callee);
        pending.addLast(state);
    }

    private static boolean simpleException(String name) {
        return switch (name) {
            case "java.lang.IllegalArgumentException", "java.lang.IllegalStateException",
                    "java.lang.RuntimeException", "java.lang.IndexOutOfBoundsException",
                    "java.lang.ArrayIndexOutOfBoundsException", "java.lang.NullPointerException",
                    "java.lang.ArithmeticException", "java.lang.Exception" -> true;
            default -> false;
        };
    }

    private boolean libraryCall(Frame caller, Invoke call) {
        var ref = call.getMethodRef();
        String cls = ref.getDeclaringClass().getName();
        var expr = call.getInvokeExp();
        if (call.isSpecial() && ref.getName().equals("<init>") && simpleException(cls)
                && expr.getArgs().isEmpty()) return true;
        if (!call.isStatic() || !(cls.equals("java.lang.Math") || cls.equals("java.lang.StrictMath")))
            return false;
        var method = ref.resolveNullable();
        if (method == null || method.getReturnType() != IntType.INT
                || method.getParamTypes().stream().anyMatch(t -> t != IntType.INT)) return false;
        var x = readInt(caller, expr.getArg(0));
        BitvectorFormula value;
        if (ref.getName().equals("abs")) {
            value = v.bool.ifThenElse(v.ints.lessThan(x, v.bv(0), true), v.ints.negate(x), x);
        } else if (ref.getName().equals("min") || ref.getName().equals("max")) {
            var y = readInt(caller, expr.getArg(1));
            var chooseX = ref.getName().equals("min")
                    ? v.ints.lessThan(x, y, true) : v.ints.greaterThan(x, y, true);
            value = v.bool.ifThenElse(chooseX, x, y);
        } else return false;
        if (call.getResult() != null) caller.env.put(call.getResult(), new IntValue(value));
        return true;
    }

    private Value read(Frame frame, Var var) {
        if (var.isConst()) return literal(var.getConstValue());
        var value = frame.env.get(var);
        if (value == null) throw new Unsupported("undefined-variable");
        return value;
    }

    private Value literal(Literal value) {
        if (value instanceof IntLiteral literal) return new IntValue(v.bv(literal.getValue()));
        if (value instanceof NullLiteral) return Ref.NULL;
        throw new Unsupported("literal");
    }

    private BitvectorFormula readInt(Frame frame, Var var) {
        if (read(frame, var) instanceof IntValue i) return i.formula();
        throw new Unsupported("expected-int");
    }

    private Ref readRef(Frame frame, Var var) {
        if (read(frame, var) instanceof Ref ref) return ref;
        throw new Unsupported("expected-reference");
    }

    private static boolean subtype(Type type, Ref ref) {
        if (ref == Ref.NULL) return false;
        if (type instanceof ClassType parent && ExceptionFlow.incompleteHierarchy(parent)
                || ref.type instanceof ClassType child && ExceptionFlow.incompleteHierarchy(child))
            throw new Unsupported("missing-class");
        return World.get().getTypeSystem().isSubtype(type, ref.type);
    }

    private Value evaluate(SymbolicState state, Exp exp) throws SolverException, InterruptedException {
        Frame frame = state.top();
        if (exp instanceof Var var) return read(frame, var);
        if (exp instanceof Literal lit) return literal(lit);
        if (exp instanceof NegExp neg) return new IntValue(v.ints.negate(readInt(frame, neg.getOperand())));
        if (exp instanceof ArrayLengthExp length) {
            var ref = readRef(frame, length.getBase());
            return nonNull(state, ref) ? new IntValue(array(state, ref).length()) : null;
        }
        if (exp instanceof CastExp cast) {
            var value = read(frame, cast.getValue());
            if (value instanceof Ref ref && ref != Ref.NULL && !subtype(cast.getCastType(), ref)) {
                raise(state, exception("ClassCastException"));
                return null;
            }
            return v.convert(value, cast.getCastType());
        }
        if (exp instanceof InstanceOfExp check) {
            boolean matches = subtype(check.getCheckedType(), readRef(frame, check.getValue()));
            return new IntValue(v.bv(matches ? 1 : 0));
        }
        if (exp instanceof BinaryExp binary) {
            var left = readInt(frame, binary.getOperand1());
            var right = readInt(frame, binary.getOperand2());
            if ((binary.getOperator() == ArithmeticExp.Op.DIV || binary.getOperator() == ArithmeticExp.Op.REM)
                    && !normal(state, v.bool.not(v.ints.equal(right, v.bv(0))), "ArithmeticException")) return null;
            return new IntValue(v.binary(binary, left, right));
        }
        throw new Unsupported("expression");
    }

    private void followEdges(SymbolicState state) throws SolverException, InterruptedException {
        Frame frame = state.top();
        var edges = frame.body.cfg().getOutEdgesOf(frame.pc).stream()
                .filter(edge -> !edge.isExceptional()).toList();
        for (CFGEdge<Stmt> edge : edges) {
            SymbolicState next = edges.size() == 1 ? state : state.copy();
            if (!queries.assume(next, edgeGuard(frame, edge))) continue;
            if (move(next.top(), edge)) pending.addLast(next);
        }
    }

    private boolean move(Frame frame, CFGEdge<Stmt> edge) {
        if (frame.body.backEdges().contains(edge)) {
            if (frame.backEdgeCount >= limits.loops()) {
                cut("loop-limit");
                return false;
            }
            frame.backEdgeCount++;
        }
        frame.pc = edge.target();
        return true;
    }

    private BooleanFormula edgeGuard(Frame frame, CFGEdge<Stmt> edge) {
        if (edge.getKind() == CFGEdge.Kind.IF_TRUE || edge.getKind() == CFGEdge.Kind.IF_FALSE) {
            var condition = ((If) edge.source()).getCondition();
            BooleanFormula guard = v.compare(condition.getOperator(),
                    read(frame, condition.getOperand1()), read(frame, condition.getOperand2()));
            return edge.getKind() == CFGEdge.Kind.IF_TRUE ? guard : v.bool.not(guard);
        }
        if (edge.isSwitchCase()) {
            return v.ints.equal(readInt(frame, ((SwitchStmt) edge.source()).getVar()),
                    v.bv(edge.getCaseValue()));
        }
        if (edge.getKind() == CFGEdge.Kind.SWITCH_DEFAULT) {
            var stmt = (SwitchStmt) edge.source();
            BitvectorFormula value = readInt(frame, stmt.getVar());
            BooleanFormula guard = v.bool.makeTrue();
            for (int caseValue : stmt.getCaseValues()) {
                guard = v.bool.and(guard, v.bool.not(v.ints.equal(value, v.bv(caseValue))));
            }
            return guard;
        }
        return v.bool.makeTrue();
    }

    private static Ref exception(String name) {
        return new Ref(World.get().getTypeSystem().getClassType("java.lang." + name));
    }

    private boolean nonNull(SymbolicState state, Ref ref) {
        if (ref != Ref.NULL) return true;
        raise(state, exception("NullPointerException"));
        return false;
    }

    /** Only fork an exceptional path if some frame might catch the exception.
     * The normal continuation must always exclude the exceptional case. */
    private boolean normal(SymbolicState state, BooleanFormula guard, String exception)
            throws SolverException, InterruptedException {
        if (!v.bool.isTrue(guard) && state.stack.stream()
                .anyMatch(f -> !f.body.cfg().getIR().getExceptionEntries().isEmpty())) {
            var failed = state.copy();
            if (queries.assume(failed, v.bool.not(guard))) raise(failed, exception(exception));
        }
        return queries.assume(state, guard);
    }

    private void raise(SymbolicState state, Ref thrown) {
        Stmt location = state.top().pc;
        while (true) {
            Frame frame = state.top();
            for (var entry : frame.body.cfg().getIR().getExceptionEntries()) {
                int index = location.getIndex();
                if (entry.start().getIndex() <= index && index < entry.end().getIndex()
                        && subtype(entry.catchType(), thrown)) {
                    frame.env.put(entry.handler().getExceptionRef(), thrown);
                    frame.pc = entry.handler();
                    pending.addLast(state);
                    return;
                }
            }
            // In a suspended caller the protected instruction is the invoke,
            // not the pc at which a normal return would have resumed.
            if (frame.callSite == null) {
                if (frame.method().isStaticInitializer()) cut("initializer-exception");
                return;
            }
            location = frame.callSite;
            state.stack.remove(state.stack.size() - 1);
        }
    }
}
