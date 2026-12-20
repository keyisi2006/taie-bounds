package bounds;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.IntType;

import java.io.IOException;
import java.util.*;

import static bounds.Octagon.Range;

/** Java library summaries shared by both abstract stages of one analysis. */
final class JavaModel {
    private final Map<Invoke, Range> enums = new HashMap<>();
    // javac emits Object.clone followed by checkcast. Keep a length on
    // single-definition Object temporaries, even if the source gets rebound.
    private final Map<Var, ArrayType> cloneTemps = new HashMap<>();
    final FixedArrays arrays;

    JavaModel(Collection<CFG<Stmt>> cfgs, boolean compilerClasspath) {
        Map<JClass, Integer> counts = new HashMap<>();
        for (var cfg : cfgs) {
            collectClones(cfg);
            for (Stmt s : cfg.getIR()) {
                if (!(s instanceof Invoke call) || call.isDynamic()) continue;
                var ref = call.getMethodRef();
                if (!ref.getParameterTypes().isEmpty()) continue;
                JClass type = ref.getDeclaringClass();
                boolean values = call.isStatic() && ref.getName().equals("values")
                        && ref.getReturnType() instanceof ArrayType a && a.elementType().equals(type.getType());
                boolean ordinal = !call.isStatic() && ref.getName().equals("ordinal")
                        && ref.getReturnType() == IntType.INT;
                if (!values && !ordinal) continue;
                int n = counts.computeIfAbsent(type, c -> enumCount(c, compilerClasspath));
                if (n >= 0 && values) enums.put(call, new Range(n, n));
                if (n > 0 && ordinal) enums.put(call, new Range(0, n - 1));
            }
        }
        arrays = new FixedArrays(cfgs, this);
    }

    Range enumResult(Invoke call) { return enums.get(call); }

    // Tai-e can synthesize a declaration for a missing class. It may
    // actually denote a field inherited from a different, known owner.
    static JField resolvedField(FieldStmt<?, ?> op) {
        var field = op.getFieldRef().resolveNullable();
        return field == null || field.getDeclaringClass().isPhantom() ? null : field;
    }

    static Var arrayClone(Invoke call) {
        if (!(call.getInvokeExp() instanceof InvokeInstanceExp e)
                || !(e.getBase().getType() instanceof ArrayType)) return null;
        var ref = call.getMethodRef();
        return ref.getName().equals("clone") && ref.getParameterTypes().isEmpty()
                && ref.getDeclaringClass().getName().equals("java.lang.Object") ? e.getBase() : null;
    }

    private void collectClones(CFG<Stmt> cfg) {
        var ir = cfg.getIR();
        if (ir.getStmts().stream().noneMatch(s -> s instanceof Invoke c && arrayClone(c) != null)) return;
        Set<Var> defined = new HashSet<>(), multiple = new HashSet<>();
        Map<Var, List<Var>> copies = new HashMap<>();
        Deque<Var> todo = new ArrayDeque<>();
        for (Stmt s : ir) {
            if (!(s.getDef().orElse(null) instanceof Var v) || v.getType() instanceof ArrayType) continue;
            if (ir.isThisOrParam(v) || !defined.add(v)) multiple.add(v);
            Var source = s instanceof Invoke call ? arrayClone(call) : null;
            if (source != null) {
                cloneTemps.put(v, (ArrayType) source.getType());
                todo.add(v);
            } else if (s instanceof Copy copy) {
                copies.computeIfAbsent(copy.getRValue(), ignored -> new ArrayList<>()).add(v);
            }
        }
        multiple.forEach(cloneTemps::remove);
        while (!todo.isEmpty()) {
            Var from = todo.removeFirst();
            ArrayType type = cloneTemps.get(from);
            if (type == null) continue;
            for (Var to : copies.getOrDefault(from, List.of()))
                if (!multiple.contains(to) && cloneTemps.putIfAbsent(to, type) == null) todo.addLast(to);
        }
    }

    boolean carriesLength(Var v) {
        return v.getType() instanceof ArrayType || cloneTemps.containsKey(v);
    }

    boolean safeCloneCast(Cast cast) {
        var expr = cast.getRValue();
        var type = cloneTemps.get(expr.getValue());
        return type != null && World.get().getTypeSystem().isSubtype(expr.getCastType(), type);
    }

    static boolean exits(Invoke call) {
        return call.isStatic() && call.getMethodRef().getDeclaringClass().getName().equals("java.lang.System")
                && call.getMethodRef().getSubsignature().toString().equals("void exit(int)");
    }

    private static int enumCount(JClass type, boolean compilerClasspath) {
        if (!type.isPhantom()) {
            if (!type.getModifiers().contains(Modifier.ENUM)) return -1;
            return (int) type.getDeclaredFields().stream()
                    .filter(f -> f.getModifiers().contains(Modifier.ENUM) && f.getType().equals(type.getType()))
                    .count();
        }
        // Only source compiled against the CLI's default classpath can rely on
        // those same dependencies. Do not load or initialize target classes.
        if (!compilerClasspath) return -1;
        String owner = type.getName().replace('.', '/');
        try (var bytes = JavaModel.class.getResourceAsStream("/" + owner + ".class")) {
            if (bytes == null) return -1;
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!owner.equals(node.name) || (node.access & Opcodes.ACC_ENUM) == 0) return -1;
            return (int) node.fields.stream()
                    .filter(f -> (f.access & Opcodes.ACC_ENUM) != 0 && f.desc.equals("L" + owner + ";"))
                    .count();
        } catch (IOException | IllegalArgumentException unavailable) {
            return -1;
        }
    }
}
