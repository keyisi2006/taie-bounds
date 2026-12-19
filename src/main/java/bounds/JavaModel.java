package bounds;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.IntType;

import java.io.IOException;
import java.util.*;

import static bounds.Octagon.Range;

/** Java library summaries shared by both abstract stages of one analysis. */
final class JavaModel {
    private final Map<Invoke, Range> enums = new HashMap<>();
    final FixedArrays arrays;

    JavaModel(Collection<CFG<Stmt>> cfgs, boolean compilerClasspath) {
        Map<JClass, Integer> counts = new HashMap<>();
        for (var cfg : cfgs) {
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
