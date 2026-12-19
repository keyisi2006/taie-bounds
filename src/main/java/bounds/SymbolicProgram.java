package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.classes.JMethod;
import pascal.taie.util.graph.Dominators;

import java.util.*;

import static bounds.PointerAnalysis.Instance;
import static bounds.SymbolicState.*;

/** Reuse the pointer analysis call edges, context identities and normal CFGs. */
final class SymbolicProgram {
    record Location(String method, int statement, String context) {}
    private record Caller(Instance owner, Invoke site) {}

    final List<JMethod> methods;
    private final Map<JMethod, CFG<Stmt>> cfgs = new HashMap<>();
    private final Map<JMethod, MethodBody> bodies = new HashMap<>();
    private final Map<Instance, List<Caller>> callers = new HashMap<>();
    private final Map<Location, Instance> accesses = new HashMap<>();

    SymbolicProgram(Collection<Instance> instances, List<JMethod> methods, int k) {
        this.methods = methods;
        for (Instance owner : instances) {
            var ir = owner.cfg.getIR();
            cfgs.put(ir.getMethod(), owner.cfg);
            String context = BoundsSolver.label(owner, k);
            for (Stmt s : ir) {
                if (Dimensions.access(s) != null)
                    accesses.put(new Location(ir.getMethod().getSignature(), s.getIndex(), context), owner);
            }
            owner.calls.forEach((site, calls) -> {
                for (var edge : calls.targets())
                    callers.computeIfAbsent(edge.owner(), ignored -> new ArrayList<>()).add(new Caller(owner, site));
            });
        }
    }

    MethodBody body(JMethod method) {
        return bodies.computeIfAbsent(method, key -> {
            CFG<Stmt> cfg = cfgs.computeIfAbsent(key, m -> new CFGBuilder(AnalysisConfig.of(
                    CFGBuilder.ID, "exception", null, "dump", false)).analyze(m.getIR()));
            var dominators = new Dominators<>(cfg);
            Set<Stmt> reachable = new HashSet<>();
            for (Stmt stmt : dominators.getReversePostOrder()) reachable.add(stmt);
            Set<CFGEdge<Stmt>> backEdges = new HashSet<>();
            for (Stmt stmt : cfg) {
                if (stmt == cfg.getEntry()) continue;
                for (CFGEdge<Stmt> edge : cfg.getOutEdgesOf(stmt)) {
                    if (edge.isExceptional() || edge.target() == cfg.getExit()) continue;
                    // Normal CFGs omit exceptional edges, so catch-block loops are not in RPO.
                    boolean back = reachable.contains(stmt)
                            ? dominators.dominates(edge.target(), edge.source())
                            : edge.target().getIndex() <= edge.source().getIndex();
                    if (back) backEdges.add(edge);
                }
            }
            return new MethodBody(cfg, Set.copyOf(backEdges));
        });
    }

    /** Reverse reachability for one UNKNOWN instruction in one clone. An
     * ordinary call may also matter when the target is after its return.
     * Keep all of a method with handlers, since its CFG omits exceptional edges. */
    final class Goal {
        final Instance owner;
        final Stmt statement;
        final Set<Instance> roots = new LinkedHashSet<>();
        private final Map<Instance, Set<Stmt>> relevant = new LinkedHashMap<>();

        Goal(Location location) {
            owner = Objects.requireNonNull(accesses.get(location));
            statement = owner.cfg.getIR().getStmt(location.statement());
            Deque<Caller> work = new ArrayDeque<>();
            mark(owner, statement, work);
            while (!work.isEmpty()) {
                var caller = work.removeFirst();
                mark(caller.owner, caller.site, work);
            }
        }

        private void mark(Instance instance, Stmt start, Deque<Caller> work) {
            var cfg = instance.cfg;
            var seen = relevant.computeIfAbsent(instance, ignored -> new HashSet<>());
            if (seen.contains(start)) return;
            boolean first = seen.isEmpty();
            if (!cfg.getIR().getExceptionEntries().isEmpty()) {
                cfg.forEach(seen::add);
            } else {
                var todo = new ArrayDeque<Stmt>();
                todo.add(start);
                while (!todo.isEmpty()) {
                    var current = todo.removeFirst();
                    if (seen.add(current)) todo.addAll(cfg.getPredsOf(current));
                }
            }
            if (first) {
                if (instance.root) roots.add(instance);
                work.addAll(callers.getOrDefault(instance, List.of()));
            }
        }

        boolean matches(Frame frame) { return owner == frame.owner && statement == frame.pc; }

        boolean needed(SymbolicState state) {
            for (Frame frame : state.stack) {
                if (frame.owner != null && relevant.getOrDefault(frame.owner, Set.of()).contains(frame.pc))
                    return true;
            }
            return false;
        }
    }
}
