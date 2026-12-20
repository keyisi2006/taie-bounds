package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;

import java.util.*;

/**
 * Propagate caller demand to normal returns before local liveness intersects
 * it with availability. A return can itself forward another call's result,
 * so solve all contexts together, including recursive calls.
 */
final class ReturnLiveness {
    private record Fact(HeapPlan heap, Stmt stmt, Var path) {}
    private record Source(HeapPlan callee, Var param, FieldFlow flow) {}

    private final Map<Fact, List<Source>> candidates = new HashMap<>();
    private final Map<HeapPlan, Map<Catch, List<Stmt>>> throwers = new HashMap<>();
    private final Set<Fact> seen = new HashSet<>();
    private final Deque<Fact> work = new ArrayDeque<>();

    void candidate(HeapPlan caller, Invoke site, Var path, HeapPlan callee, Var param, FieldFlow flow) {
        candidates.computeIfAbsent(new Fact(caller, site, path), ignored -> new ArrayList<>())
                .add(new Source(callee, param, flow));
    }

    void solve(Collection<HeapPlan> plans) {
        if (candidates.isEmpty()) return;
        for (var heap : plans) {
            var owner = heap.owner;
            var paths = heap.paths;
            paths.uses.forEach((s, vars) -> vars.forEach(v -> enqueue(heap, s, v)));
            for (Stmt s : owner.exceptions.escaping())
                for (Var v : paths.snapshots) enqueue(heap, s, v);
            if (owner.cfg.getIR().getExceptionEntries().isEmpty()) continue;
            Map<Catch, List<Stmt>> preds = new HashMap<>();
            for (Stmt s : owner.cfg)
                for (Catch handler : owner.exceptions.handlers(s))
                    preds.computeIfAbsent(handler, ignored -> new ArrayList<>()).add(s);
            throwers.put(heap, preds);
        }
        while (!work.isEmpty() && !candidates.isEmpty()) visit(work.removeFirst());
    }

    private void enqueue(HeapPlan heap, Stmt stmt, Var path) {
        var fact = new Fact(heap, stmt, path);
        if (seen.add(fact)) work.addLast(fact);
    }

    private void visit(Fact fact) {
        var heap = fact.heap();
        Var path = fact.path();
        for (Stmt pred : heap.owner.cfg.getPredsOf(fact.stmt())) {
            if (pred instanceof Invoke call) demand(heap, call, path);
            // A strong definition kills the old value. A weak store can
            // preserve it. Only reference copies and casts copy another path.
            boolean killed = false;
            for (var update : heap.paths.updates.getOrDefault(pred, List.of())) {
                if (update.target() != path) continue;
                if (!update.weak()) killed = true;
                if (update.source() != null && (pred instanceof Copy || pred instanceof Cast))
                    enqueue(heap, pred, update.source());
            }
            if (!killed) enqueue(heap, pred, path);
        }
        // A failed instruction did not assign its result. Handler demand
        // reaches the pre-state without requesting a normal return.
        if (fact.stmt() instanceof Catch handler)
            for (Stmt pred : throwers.getOrDefault(heap, Map.of()).getOrDefault(handler, List.of()))
                enqueue(heap, pred, path);
    }

    private void demand(HeapPlan caller, Invoke site, Var path) {
        // Consume each (call, path) once, including all possible targets.
        var sources = candidates.remove(new Fact(caller, site, path));
        if (sources == null) return;
        for (var source : sources) {
            var callee = source.callee();
            for (Stmt s : callee.owner.cfg.getIR()) {
                if (!(s instanceof Return ret)) continue;
                // Project alongside the result, without a write or snapshot.
                source.flow().onReturn(ret).link(source.param(), path);
                caller.paths.returned.computeIfAbsent(site, ignored -> new HashSet<>()).add(path);
                callee.paths.use(ret, source.param());
                enqueue(callee, ret, source.param());
            }
        }
    }
}
