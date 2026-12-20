package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JClass;

import java.util.*;

/** A JVM-triggered initializer can change both reference and numeric fields
 * before the active use. Compute these barriers once on the normal CFG. */
final class ClassInitialization {
    private ClassInitialization() {}

    static Set<Stmt> barriers(CFG<Stmt> cfg) {
        var ir = cfg.getIR();
        Map<Stmt, JClass> triggers = new HashMap<>();
        Set<Stmt> result = new HashSet<>();
        for (Stmt s : ir) {
            var c = activeUse(s, result);
            if (c != null && c != ir.getMethod().getDeclaringClass()
                    && hasInitializer(c, new HashSet<>())) triggers.put(s, c);
        }
        if (triggers.isEmpty()) return result;
        Map<Stmt, Set<JClass>> ready = new HashMap<>();
        Deque<Stmt> work = new ArrayDeque<>();
        ready.put(cfg.getEntry(), new HashSet<>());
        work.add(cfg.getEntry());
        ir.getExceptionEntries().forEach(e -> {
            ready.put(e.handler(), new HashSet<>());
            work.add(e.handler());
        });
        while (!work.isEmpty()) {
            Stmt s = work.removeFirst();
            var out = new HashSet<>(ready.get(s));
            JClass c = triggers.get(s);
            if (c != null && out.add(c)) result.add(s);
            for (Stmt next : cfg.getSuccsOf(s)) {
                var prior = ready.get(next);
                if (prior == null) {
                    ready.put(next, new HashSet<>(out));
                    work.addLast(next);
                } else if (prior.retainAll(out)) work.addLast(next);
            }
        }
        return result;
    }

    private static JClass activeUse(Stmt s, Set<Stmt> result) {
        if (s instanceof New n && n.getRValue() instanceof NewInstance a)
            return a.getType().getJClass();
        if (s instanceof Invoke call && call.isStatic()) {
            var method = call.getMethodRef().resolveNullable();
            if (method != null && !method.getDeclaringClass().isPhantom()) return method.getDeclaringClass();
            result.add(s);
        }
        if (s instanceof FieldStmt<?, ?> access && access.isStatic()) {
            var field = JavaModel.resolvedField(access);
            if (field != null) return field.getDeclaringClass();
            result.add(s);
        }
        return null;
    }

    private static boolean hasInitializer(JClass c, Set<JClass> seen) {
        if (c == null || !seen.add(c)) return false;
        if (c.isPhantom() || c.getClinit() != null || hasInitializer(c.getSuperClass(), seen)) return true;
        return c.getInterfaces().stream().anyMatch(i -> hasInitializer(i, seen));
    }
}
