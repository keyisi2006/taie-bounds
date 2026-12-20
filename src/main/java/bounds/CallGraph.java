package bounds;

import pascal.taie.World;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ClassType;
import pascal.taie.util.graph.SCC;
import pascal.taie.util.graph.SimpleGraph;

import java.util.*;

/** Conservative CHA for entry selection, recursive SCCs and unknown receivers. */
final class CallGraph {
    record Targets(List<JMethod> methods, boolean opaque) {}
    private static final Targets UNKNOWN = new Targets(List.of(), true);

    private final Map<Invoke, Targets> sites = new HashMap<>();
    final Set<JMethod> roots = new LinkedHashSet<>();
    final Set<JMethod> recursive = new HashSet<>();

    CallGraph(List<JMethod> methods, String entry, boolean closedWorld) {
        // A lambda can supply an implementation absent from the class hierarchy.
        if (closedWorld && methods.stream().anyMatch(m -> m.getIR().getStmts().stream()
                .anyMatch(s -> s instanceof Invoke call && call.isDynamic()))) {
            System.err.println("bounds: invokedynamic found, using open-world dispatch");
            closedWorld = false;
        }
        var graph = new SimpleGraph<JMethod>();
        Set<JMethod> app = new HashSet<>(methods);
        for (JMethod caller : methods) {
            graph.addNode(caller);
            for (Stmt s : caller.getIR()) {
                if (!(s instanceof Invoke call)) continue;
                Targets targets = resolve(call, app, closedWorld);
                sites.put(call, targets);
                for (var callee : targets.methods()) graph.addEdge(caller, callee);
            }
        }
        var scc = new SCC<>(graph);
        scc.getTrueComponents().forEach(recursive::addAll);
        entry = entry.strip();
        if (entry.equals("all")) {
            roots.addAll(methods);
        } else if (entry.equals("auto")) {
            JMethod main = World.get().getMainMethod();
            if (app.contains(main)) {
                roots.add(main);
            } else {
                for (JMethod m : methods) {
                    if (m.isStatic() && m.isPublic()
                            && m.getSubsignature().toString().equals("void main(java.lang.String[])"))
                        roots.add(m);
                }
            }
            if (roots.isEmpty()) {
                // A root can itself be mutually recursive. Select whole source SCCs.
                for (List<JMethod> component : scc.getComponents()) {
                    Set<JMethod> members = new HashSet<>(component);
                    boolean incoming = component.stream().flatMap(m -> graph.getPredsOf(m).stream())
                            .anyMatch(m -> !members.contains(m));
                    if (!incoming) roots.addAll(component);
                }
            }
        } else {
            Set<String> requested = new LinkedHashSet<>();
            for (String token : entry.split(",", -1)) {
                String name = token.strip();
                if (name.isEmpty() || name.equals("auto") || name.equals("all"))
                    throw new IllegalArgumentException("Expected auto, all or a comma-separated list of Class.method entries");
                requested.add(name);
            }
            Set<String> missing = new LinkedHashSet<>(requested);
            for (JMethod m : methods) {
                String name = m.getDeclaringClass().getName() + "." + m.getName();
                if (requested.contains(name)) {
                    roots.add(m); // Include every overload, even after the first match.
                    missing.remove(name);
                }
            }
            if (!missing.isEmpty()) throw new IllegalArgumentException(
                    "No application entry for " + String.join(", ", missing));
        }
        // The ordinary IR has no explicit sites for JVM-triggered class initialization.
        methods.stream().filter(JMethod::isStaticInitializer).forEach(roots::add);
    }

    Targets targets(Invoke site) { return sites.get(site); }

    private static Targets resolve(Invoke call, Set<JMethod> app, boolean closedWorld) {
        if (call.isDynamic()) return UNKNOWN;
        var ref = call.getMethodRef();
        var target = ref.resolveNullable();
        if (call.isStatic() || call.isSpecial() || target != null && (target.isFinal() || target.isPrivate())) {
            return app.contains(target) ? new Targets(List.of(target), false) : UNKNOWN;
        }
        var base = ((InvokeInstanceExp) call.getInvokeExp()).getBase();
        if (!(base.getType() instanceof ClassType type)) return UNKNOWN;
        var hierarchy = World.get().getClassHierarchy();
        Set<JMethod> known = new HashSet<>();
        var declared = type.getJClass();
        if (declared == null) return UNKNOWN;
        boolean opaque = !closedWorld && !declared.isFinal();
        for (JClass receiver : hierarchy.getAllSubclassesOf(declared)) {
            if (receiver.isInterface() || receiver.isAbstract()) continue;
            JMethod impl = hierarchy.dispatch(receiver, ref);
            if (app.contains(impl)) known.add(impl);
            else opaque = true;
        }
        if (known.isEmpty()) return UNKNOWN;
        return new Targets(known.stream().sorted(Comparator.comparing(JMethod::getSignature)).toList(), opaque);
    }
}
