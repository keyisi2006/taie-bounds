package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArrayAccess;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.Stmt;

import java.util.*;

/** One forward, intraprocedural fixpoint. No state is shared across methods. */
final class BoundsSolver {
    record Result(String method, int line, int statement, String kind, String array, String index,
                  String status, String lower, String relativeUpper, int dimensions, String note) {}

    private final CFG<Stmt> cfg;
    private final Dimensions dims;
    private final Transfer transfer;
    private final Set<Stmt> roots = new HashSet<>();
    private final Map<Stmt, Octagon> in = new HashMap<>();
    private final Map<Stmt, Octagon> raw = new HashMap<>();
    private final Map<Stmt, Integer> increases = new HashMap<>();
    private final Set<Stmt> queued = new HashSet<>();
    private final Queue<Stmt> queue = new ArrayDeque<>();

    BoundsSolver(IR ir, Dimensions.Mode mode) {
        cfg = new CFGBuilder(AnalysisConfig.of(CFGBuilder.ID, "exception", null, "dump", false)).analyze(ir);
        dims = new Dimensions(ir, cfg, mode);
        transfer = new Transfer(dims);
        roots.add(cfg.getEntry());
        // Exception reachability is over-approximated. Never prove a handler dead merely
        // because the normal-flow CFG has no edge into the catch.
        ir.getExceptionEntries().forEach(e -> roots.add(e.handler()));
    }

    List<Result> analyze() {
        String reason = fixpoint();
        if (reason == null) {
            narrow();
            narrow();
        }
        List<Result> results = new ArrayList<>();
        for (Stmt s : cfg.getIR()) {
            ArrayAccess a = Dimensions.access(s);
            if (a == null) continue;
            Octagon fact = in.get(s);
            String status, lower = "-", upper = "-";
            if (reason != null) {
                status = "UNKNOWN";
            } else if (fact == null) {
                status = "UNREACHABLE";
            } else {
                // Read the incoming index, including when the load overwrites the index.
                long min = fact.range(a.getIndex()).low();
                long rel = fact.upper(a.getIndex(), a.getBase(), false);
                lower = Long.toString(min);
                upper = Long.toString(rel);
                status = min >= 0 && rel < 0 ? "SAFE" : "UNKNOWN";
            }
            results.add(new Result(cfg.getIR().getMethod().getSignature(), s.getLineNumber(),
                    s.getIndex(), s instanceof LoadArray ? "read" : "write",
                    a.getBase().getName(), a.getIndex().getName(), status, lower, upper,
                    dims.dims.size(), reason != null ? reason : dims.truncated ? "dimension-cap" : "-"));
        }
        return results;
    }

    private String fixpoint() {
        long m = 2L * dims.dims.size();
        if (m * m * cfg.getIR().getStmts().size() > 12_000_000L) return "matrix-budget";
        Octagon top = Octagon.top(dims);
        for (Stmt root : roots) offer(root, top);
        int budget = 100 * (cfg.getIR().getStmts().size() + 1);
        while (!queue.isEmpty()) {
            if (--budget < 0) return "iteration-budget";
            Stmt s = queue.remove();
            queued.remove(s);
            Octagon out = transfer.statement(s, in.get(s));
            for (CFGEdge<Stmt> e : cfg.getOutEdgesOf(s)) {
                if (e.target() != cfg.getExit()) offer(e.target(), transfer.edge(e, out));
            }
        }
        return null;
    }

    private void offer(Stmt s, Octagon incoming) {
        if (incoming == null) return;
        Octagon old = in.get(s);
        Octagon next = old == null ? incoming : old.join(incoming);
        if (next == old) return;
        if (old != null && dims.headers.contains(s) && increases.merge(s, 1, Integer::sum) > 1) {
            Octagon w = raw.getOrDefault(s, old).widen(next);
            raw.put(s, w);
            next = w.copy().close();
        }
        in.put(s, next);
        if (queued.add(s)) queue.add(s);
    }

    // Descending sweeps. Re-evaluate all incoming paths before intersecting with
    // the previous over-approximation. A finite number of sweeps suffices for soundness.
    private void narrow() {
        for (Stmt s : cfg.getIR()) {
            if (roots.contains(s) || !in.containsKey(s)) continue;
            Octagon pred = null;
            for (CFGEdge<Stmt> e : cfg.getInEdgesOf(s)) {
                Octagon before = in.get(e.source());
                if (before == null) continue;
                Octagon contribution = transfer.edge(e, transfer.statement(e.source(), before));
                pred = pred == null ? contribution : pred.join(contribution);
            }
            Octagon old = in.get(s);
            Octagon next = pred == null ? null : old.same(pred) ? old : old.intersect(pred);
            if (next == null) in.remove(s);
            else in.put(s, next);
        }
    }
}
