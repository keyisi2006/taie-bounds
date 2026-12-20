package bounds;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.sosy_lab.java_smt.api.Model;
import pascal.taie.World;
import pascal.taie.ir.exp.Var;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.*;

import java.util.*;
import java.util.function.Consumer;

import static bounds.Bitvectors.*;
import static bounds.PointerAnalysis.Instance;
import static bounds.SymbolicState.*;

/** Entry states and their inverse, a concrete input description for a model.
 * B2's array symbols now use BV32, with no small-input restriction on a proof. */
final class SymbolicInputs {
    private static final int MAX_VARIANTS = 128;
    private static final int INLINE_LENGTH = 64;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final SymbolicProgram program;
    private final Bitvectors v;
    private final Consumer<String> incomplete;

    SymbolicInputs(SymbolicProgram program, Bitvectors v, Consumer<String> incomplete) {
        this.program = program;
        this.v = v;
        this.incomplete = incomplete;
    }

    List<SymbolicState> start(Instance root) {
        var ir = root.cfg.getIR();
        var method = ir.getMethod();
        var initial = new SymbolicState(v.bool.makeTrue());
        initial.stack.add(new Frame(program.body(method), root, null));
        List<SymbolicState> variants = List.of(initial);
        if (!method.isStatic()) {
            if (method.isConstructor()) {
                if (method.getDeclaringClass().isAbstract()) throw new Unsupported("abstract-entry");
                // A subclass may run this constructor with overridden methods.
                if (!method.getDeclaringClass().isFinal()) incomplete.accept("object-input");
                bind(initial, ir.getThis(), new Ref(method.getDeclaringClass().getType()));
            } else {
                variants = parameter(variants, ir.getThis(), true);
            }
        }
        for (Var param : ir.getParams()) variants = parameter(variants, param, false);
        for (var state : variants) {
            // Execute constructors in argument order in the same heap, before
            // the entry. These frames are not call sites in the analyzed code.
            for (int i = state.constructions.size() - 1; i >= 0; i--) {
                var setup = state.constructions.get(i);
                var body = program.body(setup.constructor());
                var frame = new Frame(body, null, null);
                var ctor = body.cfg().getIR();
                frame.env.put(ctor.getThis(), setup.object());
                for (int j = 0; j < setup.arguments().size(); j++)
                    frame.env.put(ctor.getParam(j), setup.arguments().get(j));
                state.stack.add(frame);
            }
        }
        return variants;
    }

    private static void bind(SymbolicState state, Var param, Value value) {
        state.top().env.put(param, value);
        state.inputs.add(value);
    }

    private List<SymbolicState> parameter(List<SymbolicState> states, Var param, boolean receiver) {
        List<SymbolicState> result = new ArrayList<>();
        Type type = param.getType();
        for (var state : states) {
            if (full(result)) break;
            String name = "entry_arg_" + state.inputs.size();
            if (type instanceof PrimitiveType) {
                bind(state, param, scalar(name, type));
                result.add(state);
                continue;
            }
            if (type instanceof ArrayType array) {
                var next = state.copy();
                bind(next, param, array(next, array, name));
                result.add(next);
            } else if (type instanceof ClassType) {
                // A constructed receiver is a real witness, but does not cover
                // all possible pre-existing objects or user-defined subclasses.
                incomplete.accept("object-input");
                for (var ctor : program.methods) {
                    if (!ctor.isConstructor() || ctor.getDeclaringClass().isAbstract()) continue;
                    var concrete = ctor.getDeclaringClass().getType();
                    if (!World.get().getTypeSystem().isSubtype(type, concrete)) continue;
                    if (receiver && !concrete.equals(type)) continue;
                    if (full(result)) break;
                    var next = state.copy();
                    try {
                        var object = new Ref(concrete);
                        var args = new ArrayList<Value>();
                        for (Type t : ctor.getParamTypes()) {
                            String symbol = name + "_ctor_" + args.size();
                            if (t instanceof ArrayType a) args.add(array(next, a, symbol));
                            else if (t instanceof ReferenceType) args.add(Ref.NULL);
                            else args.add(scalar(symbol, t));
                        }
                        next.constructions.add(new Construction(object, ctor, args));
                        bind(next, param, object);
                        result.add(next);
                    } catch (Unsupported ignored) {
                        // Other constructors, compatible aliases and null remain possible.
                    }
                }
            } else throw new Unsupported("parameter");
            if (receiver) continue;
            // One branch per compatible equivalence class of earlier references.
            Set<Ref> seen = new HashSet<>();
            // The freshly allocated receiver cannot be a constructor argument.
            int first = state.top().method().isConstructor() ? 1 : 0;
            for (int i = first; i < state.inputs.size(); i++) {
                Value value = state.inputs.get(i);
                if (value instanceof Ref ref && ref != Ref.NULL && seen.add(ref)
                        && World.get().getTypeSystem().isSubtype(type, ref.type)) {
                    if (full(result)) break;
                    var next = state.copy();
                    bind(next, param, ref);
                    result.add(next);
                }
            }
            if (!full(result)) {
                bind(state, param, Ref.NULL);
                result.add(state);
            }
        }
        return result;
    }

    private boolean full(List<SymbolicState> states) {
        if (states.size() < MAX_VARIANTS) return false;
        incomplete.accept("input-limit");
        return true;
    }

    private Value scalar(String name, Type type) {
        return new IntValue(v.narrow(v.ints.makeVariable(32, name), type));
    }

    private Ref array(SymbolicState state, ArrayType type, String name) {
        var length = v.ints.makeVariable(32, name + "_length");
        state.pathCondition = v.bool.and(state.pathCondition, v.ints.greaterOrEquals(length, v.bv(0), true));
        // Reference inputs may have covariant runtime types and arbitrary
        // contents. Reading an unmodeled element will stop that path.
        if (type.elementType() instanceof ReferenceType) incomplete.accept("reference-array-input");
        var object = new ArrayObject(length, v.arrays.makeArray(name, BV, BV), null);
        var ref = state.allocate(type, object);
        state.original.put(ref, object);
        return ref;
    }

    String format(SymbolicState state, Model model) {
        Map<String, Object> input = new LinkedHashMap<>();
        Map<Ref, String> seen = new HashMap<>();
        int first = 0;
        if (!state.stack.get(0).method().isStatic()) {
            input.put("this", render(state, model, state.inputs.get(0), "this", seen));
            first++;
        }
        var args = new ArrayList<>();
        for (int i = first; i < state.inputs.size(); i++)
            args.add(render(state, model, state.inputs.get(i), "args[" + (i - first) + "]", seen));
        input.put("args", args);
        try {
            return JSON.writeValueAsString(input);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize input", e);
        }
    }

    private Object render(SymbolicState state, Model model, Value value, String name, Map<Ref, String> seen) {
        if (value instanceof IntValue i) return signed(model, i.formula());
        if (value == Ref.NULL) return null;
        Ref ref = (Ref) value;
        String alias = seen.putIfAbsent(ref, name);
        if (alias != null) return Map.of("alias", alias);
        if (state.original.containsKey(ref)) return formatArray(state, model, ref);
        for (var setup : state.constructions) {
            if (setup.object() != ref) continue;
            var args = new ArrayList<>();
            for (var arg : setup.arguments())
                args.add(render(state, model, arg, name + ".args[" + args.size() + "]", seen));
            var obj = new LinkedHashMap<String, Object>();
            obj.put("new", setup.constructor().getSignature());
            obj.put("args", args);
            return obj;
        }
        return Map.of("uninitialized", ref.type.toString()); // constructor entry
    }

    private Object formatArray(SymbolicState state, Model model, Ref ref) {
        var array = state.original.get(ref);
        int length = signed(model, array.length());
        var element = ((ArrayType) ref.type).elementType();
        if (length <= INLINE_LENGTH) {
            var result = new ArrayList<Integer>(length);
            for (int i = 0; i < length; i++) {
                result.add(element instanceof ReferenceType ? null
                        : Bitvectors.intLike(element) ? element(model, array, element, i) : 0);
            }
            return result;
        }
        // A path can only observe the input at its reads. Avoid materializing
        // a billion-element array for a wraparound counterexample.
        Map<Integer, Integer> elements = new TreeMap<>();
        if (Bitvectors.intLike(element)) {
            for (var read : state.reads) {
                if (read.array() != ref) continue;
                int index = signed(model, read.index());
                int value = element(model, array, element, index);
                if (value != 0) elements.put(index, value);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("length", length);
        result.put("default", element instanceof ReferenceType ? null : 0);
        result.put("elements", elements);
        return result;
    }

    private int element(Model model, ArrayObject array, Type type, int index) {
        return signed(model, v.narrow(v.arrays.select(array.contents(), v.bv(index)), type));
    }
}
