package bounds;

import pascal.taie.World;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ClassType;
import pascal.taie.util.graph.SCC;
import pascal.taie.util.graph.SimpleGraph;

import java.util.*;

/** Application-only call graph. A site may have both known and opaque alternatives. */
final class CallGraph {
    record Targets(List<JMethod> methods, boolean opaque) {}
    private static final Targets UNKNOWN = new Targets(List.of(), true);

    private final Map<Invoke, Targets> sites = new HashMap<>();
    final Set<JMethod> roots = new LinkedHashSet<>();
    final Set<JMethod> recursive = new HashSet<>();

    CallGraph(List<JMethod> methods, String entry, boolean closedWorld) {
        var graph = new SimpleGraph<JMethod>();
        Set<JMethod> app = new HashSet<>(methods);
        for (JMethod caller : methods) {
            graph.addNode(caller);
            Map<Var, Set<JClass>> allocated = allocations(caller.getIR());
            for (Stmt s : caller.getIR()) {
                if (!(s instanceof Invoke call)) continue;
                Targets targets = resolve(call, app, allocated, closedWorld);
                sites.put(call, targets);
                for (var callee : targets.methods()) graph.addEdge(caller, callee);
            }
        }
        var scc = new SCC<>(graph);
        scc.getTrueComponents().forEach(recursive::addAll);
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
            for (JMethod m : methods) {
                String name = m.getDeclaringClass().getName() + "." + m.getName();
                if (name.equals(entry)) roots.add(m);
            }
            if (roots.isEmpty()) throw new IllegalArgumentException("No application entry " + entry
                    + " (expected auto, all or fully.qualified.Class.method)");
        }
        // The ordinary IR has no explicit sites for JVM-triggered class initialization.
        methods.stream().filter(JMethod::isStaticInitializer).forEach(roots::add);
    }

    Targets targets(Invoke site) { return sites.get(site); }

    // A receiver with only local allocation sources cannot be an unseen subclass.
    // For all other receivers an open hierarchy needs an additional opaque branch.
    private static Map<Var, Set<JClass>> allocations(IR ir) {
        Map<Var, List<Stmt>> defs = new HashMap<>();
        Set<Var> receivers = new LinkedHashSet<>();
        for (Stmt s : ir) {
            if (s instanceof Invoke call && call.getInvokeExp() instanceof InvokeInstanceExp exp)
                receivers.add(exp.getBase());
            if (s.getDef().orElse(null) instanceof Var v && v.getType() instanceof ClassType)
                defs.computeIfAbsent(v, ignored -> new ArrayList<>()).add(s);
        }
        Map<Var, Set<JClass>> allocated = new HashMap<>();
        for (Var base : receivers) {
            Set<JClass> types = new LinkedHashSet<>();
            Set<Var> seen = new HashSet<>();
            Deque<Var> work = new ArrayDeque<>();
            work.add(base);
            boolean known = true;
            while (known && !work.isEmpty()) {
                Var v = work.remove();
                if (!seen.add(v)) continue;
                if (ir.isThisOrParam(v) || !defs.containsKey(v)) {
                    known = false;
                    break;
                }
                for (Stmt s : defs.get(v)) {
                    if (s instanceof New n && n.getRValue() instanceof NewInstance a)
                        types.add(a.getType().getJClass());
                    else if (s instanceof Copy copy) work.add(copy.getRValue());
                    else if (s instanceof Cast cast) work.add(cast.getRValue().getValue());
                    else known = false;
                }
            }
            if (known && !types.isEmpty() && !types.contains(null)) allocated.put(base, types);
        }
        return allocated;
    }

    private static Targets resolve(Invoke call, Set<JMethod> app,
                                   Map<Var, Set<JClass>> allocated, boolean closedWorld) {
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
        boolean opaque = !closedWorld && !declared.isFinal() && !allocated.containsKey(base);
        Collection<JClass> receivers = allocated.containsKey(base)
                ? allocated.get(base) : hierarchy.getAllSubclassesOf(declared);
        for (JClass receiver : receivers) {
            if (receiver.isInterface() || receiver.isAbstract()) continue;
            JMethod impl = hierarchy.dispatch(receiver, ref);
            if (app.contains(impl)) known.add(impl);
            else opaque = true;
        }
        if (known.isEmpty()) return UNKNOWN;
        return new Targets(known.stream().sorted(Comparator.comparing(JMethod::getSignature)).toList(), opaque);
    }
}
