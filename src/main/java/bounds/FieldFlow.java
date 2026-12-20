package bounds;

import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.language.type.ClassType;

import java.util.*;

import static bounds.AccessPaths.Path;
import static bounds.Octagon.Binding;
import static bounds.PointerAnalysis.Target;
import static bounds.PointsTo.*;

/**
 * Cross-representation projections for one dispatch edge. Heap-to-heap
 * bindings remain in CallBinding, including effects through hidden references.
 * Only definite, non-summary locations can participate in equalities.
 */
final class FieldFlow {
    static final FieldFlow EMPTY = new FieldFlow();

    private record Alternatives(List<Var> sources, Var dest) {}

    static final class Projection {
        final List<Binding> bindings = new ArrayList<>();
        private final List<Alternatives> alternatives = new ArrayList<>();

        boolean link(Var from, Var to) {
            if (from == null || to == null) return false;
            bindings.add(new Binding(from, to));
            return true;
        }

        // A choice of heap sources is a union, not simultaneous equality.
        // A summary cell likewise gives only a range. Missing cells mean TOP.
        boolean read(HeapPlan heap, Access access, Var dest) {
            var locs = access.locations();
            if (dest == null || locs.isEmpty()) return false;
            if (locs.size() == 1 && !locs.get(0).summary())
                return link(heap.cells.get(locs.get(0)), dest);
            List<Var> sources = new ArrayList<>();
            for (var loc : locs) {
                Var v = heap.cells.get(loc);
                if (v == null) return false;
                sources.add(v);
            }
            alternatives.add(new Alternatives(sources, dest));
            return true;
        }

        Octagon restrict(Octagon source, Octagon dest) {
            for (var choice : alternatives) {
                if (dest == null) break;
                long lo = Long.MAX_VALUE, hi = Long.MIN_VALUE;
                for (Var v : choice.sources) {
                    var r = source.range(v);
                    lo = Math.min(lo, r.low());
                    hi = Math.max(hi, r.high());
                }
                dest = dest.restrictTo(choice.dest, new Octagon.Range(lo, hi));
            }
            return dest;
        }
    }

    final Projection entry = new Projection();
    final List<Binding> outputs = new ArrayList<>();
    final Map<Return, Projection> returns = new HashMap<>();

    boolean empty() {
        return entry.bindings.isEmpty() && entry.alternatives.isEmpty() && outputs.isEmpty() && returns.isEmpty();
    }

    Projection onReturn(Return ret) {
        return returns.computeIfAbsent(ret, ignored -> new Projection());
    }

    static FieldFlow plan(HeapPlan caller, Invoke site, HeapPlan callee, Target edge,
                          PointerAnalysis pointers, ReturnLiveness liveness) {
        if (callee.paths.cells.isEmpty() && caller.paths.cells.isEmpty()) return EMPTY;
        var flow = new FieldFlow();
        var in = caller.paths;
        var out = callee.paths;
        // The path may exist only at the callee (e.g. a merged context).
        for (var e : out.cells.entrySet()) {
            var key = e.getKey();
            Var formal = key.base();
            Var base = AccessPaths.actual(callee.owner, site, formal);
            if (base == null || base.isConst()) continue;
            Var path = in.cells.get(new Path(base, key.field()));
            Var param = e.getValue();
            Obj object = edge.exact().get(formal);
            var loc = object == null ? null : new InstanceField(object, key.field(), false);
            var cell = loc == null ? null : caller.cells.get(loc);
            // Both sources can constrain the same path. Without either one,
            // the path becomes available only at its first local definition or read.
            boolean fromPath = flow.entry.link(path, param);
            if (fromPath) in.use(site, path);
            boolean fromHeap = object != null
                    ? flow.entry.link(cell, param)
                    : flow.entry.read(caller, pointers.bindingAccess(caller.owner, site, base, key.field()), param);
            if (fromPath || fromHeap) out.imports.add(param);

            // A rebinding changes what param.f denotes. A new allocation at
            // the same site changes what the regular heap coordinate denotes.
            if (callee.reassigned.contains(formal)) continue;
            boolean sameBase = fromPath && base != site.getResult();
            boolean toPath = sameBase && in.clobbers.getOrDefault(site, Set.of()).contains(path);
            boolean toHeap = cell != null && edge.retained(formal) != null && callee.writes.contains(loc);
            if (!toPath && !toHeap) {
                // The two paths still denote the same field. Export their
                // relation to the result only if the caller needs it later.
                if (sameBase && !callee.owner.cfg.getIR().getMethod().isConstructor())
                    liveness.candidate(caller, site, path, callee, param, flow);
                continue;
            }
            if (toPath) {
                flow.outputs.add(new Binding(param, path));
                in.written.computeIfAbsent(site, ignored -> new HashSet<>()).add(path);
            }
            if (toHeap) flow.outputs.add(new Binding(param, cell));
            out.snapshots.add(param);
            for (Stmt s : callee.owner.cfg.getIR()) if (s instanceof Return) out.use(s, param);
        }

        // Conversely the caller may have an informative path while the
        // callee uses only a regular (possibly shared) heap coordinate.
        for (var arg : edge.exact().entrySet()) {
            Var base = AccessPaths.actual(callee.owner, site, arg.getKey());
            for (var e : in.cells.entrySet()) {
                if (e.getKey().base() != base) continue;
                var loc = new InstanceField(arg.getValue(), e.getKey().field(), false);
                Var field = callee.cells.get(loc);
                if (field == null || !callee.carries(edge, loc)) continue;
                Var path = e.getValue();
                in.use(site, path);
                flow.entry.link(path, field);
                if (site.getResult() != base && edge.retained(arg.getKey()) != null && callee.writes.contains(loc)) {
                    flow.outputs.add(new Binding(field, path));
                    in.written.computeIfAbsent(site, ignored -> new HashSet<>()).add(path);
                }
            }
        }

        Var result = site.getResult();
        if (result != null && result.getType() instanceof ClassType) {
            for (Stmt s : callee.owner.cfg.getIR()) {
                if (s instanceof Return ret && ret.getValue() != null && !ret.getValue().isConst())
                    flow.returned(caller, site, callee, edge, pointers, ret);
            }
        }
        return flow;
    }

    private void returned(HeapPlan caller, Invoke site, HeapPlan callee, Target edge,
                          PointerAnalysis pointers, Return ret) {
        Var value = ret.getValue();
        for (var e : callee.paths.cells.entrySet()) {
            if (e.getKey().base() != value) continue;
            var field = e.getKey().field();
            Var dest = caller.paths.cells.get(new Path(site.getResult(), field));
            Obj object = callee.reassigned.contains(value) ? null : edge.retained(value);
            Access access = object == null ? pointers.bindingAccess(callee.owner, ret, value, field)
                    : new Access(field, List.of(new InstanceField(object, field, false)));
            var locs = access.locations();
            Var heapDest = locs.size() == 1 && !locs.get(0).summary() && edge.output(locs.get(0))
                    ? caller.cells.get(locs.get(0)) : null;
            if (dest == null && heapDest == null) continue;
            var projection = onReturn(ret);
            Var path = e.getValue();
            callee.paths.use(ret, path);
            // Returning a reference creates no heap write. Bind its post-state
            // to a known cell only if the return actually identifies that cell.
            projection.link(path, heapDest);
            if (dest != null) {
                caller.paths.returned.computeIfAbsent(site, ignored -> new HashSet<>()).add(dest);
                projection.link(path, dest);
                if (locs.stream().allMatch(loc -> callee.carries(edge, loc)))
                    projection.read(callee, access, dest);
            }
        }
    }
}
