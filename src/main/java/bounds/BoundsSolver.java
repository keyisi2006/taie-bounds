package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.exp.ArrayAccess;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JMethod;

import java.util.*;
import java.util.stream.Collectors;

import static bounds.PointerAnalysis.Instance;
import static bounds.ExceptionFlow.Kind;

/** One worklist over (method, suffix of call sites, statement). Null facts mean bottom. */
final class BoundsSolver {
    record Result(String method, int line, int statement, String kind, String array, String index,
                  String status, String lower, String relativeUpper, int dimensions, String note) {}
    record Detail(Result result, String context) {}
    record Report(List<Result> results, List<Detail> details) {}

    private static final int JOIN_ONLY = -1;
    private static final int LOOP_DELAY = 1;
    private static final int RECURSION_DELAY = 3;
    private static final int HANDLER_DELAY = 3;

    // Only control-flow metadata is shared. Each context owns a numeric space.
    private static final class Body {
        final CFG<Stmt> cfg;
        final Set<Stmt> handlers = new LinkedHashSet<>();
        final Map<Stmt, Stmt> branchAt = new HashMap<>();
        final Map<Stmt, Stmt> callBefore = new HashMap<>();
        final List<Frame> frames = new ArrayList<>();
        final int recursionDelay;

        Body(CFG<Stmt> cfg, CallGraph graph) {
            this.cfg = cfg;
            var ir = cfg.getIR();
            recursionDelay = graph != null && graph.recursive.contains(ir.getMethod())
                    ? RECURSION_DELAY : JOIN_ONLY;
            ir.getExceptionEntries().forEach(e -> handlers.add(e.handler()));
            if (graph != null) {
                for (Stmt s : ir) {
                    if (!(s instanceof If test) || handlers.contains(test)) continue;
                    Set<Stmt> preds = cfg.getPredsOf(test);
                    if (preds.size() == 1 && preds.iterator().next() instanceof Invoke call
                            && call.getResult() != null && test.getUses().contains(call.getResult())) {
                        // Consume a direct test of a returned value before joining exits.
                        branchAt.put(call, test);
                        callBefore.put(test, call);
                    }
                }
            }
        }
    }

    private record Point(Frame frame, Stmt stmt) {}
    private record Link(Point site, Frame target, CallBinding binding) {}

    private static final class Slot {
        Octagon fact;
        Octagon raw;
        int increases;

        boolean update(Octagon incoming, int delay) {
            Octagon next = fact == null ? incoming : fact.join(incoming);
            if (next == fact) return false;
            if (delay == JOIN_ONLY) {
                // An outer iteration can change the entry of an inner loop.
                // Accept it without spending the back-edge delay. Keep raw
                // above fact, preserving every bound already sent to infinity.
                if (raw != null) raw = raw.join(incoming);
            } else if (fact != null && ++increases > delay) {
                raw = (raw == null ? fact : raw).widen(next);
                next = raw.copy().close();
                // Reduction may restore every dropped bound. Keep raw, but
                // avoid scheduling work for an unchanged closed state.
                if (fact.same(next)) return false;
            }
            fact = next;
            return true;
        }

        void refine(Octagon pred) {
            if (pred == null) fact = null;
            else if (fact != null && !fact.same(pred)) fact = fact.intersect(pred);
        }
    }

    private static final class Frame {
        final Body body;
        final Instance instance;
        final Dimensions dims;
        final Liveness live;
        final Transfer transfer;
        Octagon initial;
        final Map<Stmt, Slot> in = new HashMap<>();
        // javac often funnels true/false or ternary values into one Return.
        // A separate slot per incoming edge retains the alternatives.
        final Map<CFGEdge<Stmt>, Slot> exits = new LinkedHashMap<>();
        final Map<Kind, Slot> failures = new LinkedHashMap<>();
        final List<Link> callers = new ArrayList<>();
        final Map<Invoke, List<Link>> calls = new HashMap<>();
        int remaining;

        Frame(Body body, Instance instance, Dimensions dims) {
            this.body = body;
            this.instance = instance;
            this.dims = dims;
            live = new Liveness(dims);
            transfer = new Transfer(dims);
            remaining = 200 * (body.cfg.getIR().getStmts().size() + 1);
        }

        Octagon at(Stmt s) {
            Slot slot = in.get(s);
            if (slot == null || slot.fact == null) return null;
            return instance.barriers.contains(s) ? slot.fact.havoc() : slot.fact;
        }

        Octagon initial() {
            if (initial == null) {
                initial = Octagon.top(live.input(body.cfg.getEntry()));
                for (var e : dims.snapshots.entrySet()) {
                    var p = e.getKey();
                    initial = initial.assign(e.getValue(), initial.range(p), p, 1, 0);
                }
            }
            return initial;
        }
    }

    Collection<Instance> instances() { return spaces.keySet(); }

    static String label(Instance instance, int k) {
        if (k == 0) return "*";
        if (instance.context.isEmpty()) return "ROOT";
        return instance.context.stream().map(s -> s.getContainer().getSignature()
                + "@" + s.getIndex() + "(L" + s.getLineNumber() + ")")
                .collect(Collectors.joining(" -> "));
    }

    static final class Budget extends RuntimeException {
        Budget(String message) { super(message); }
    }

    private final Map<JMethod, Body> bodies = new LinkedHashMap<>();
    private final CallGraph graph;
    private final int k;
    private final Set<Point> queued = new HashSet<>();
    private final Queue<Point> queue = new ArrayDeque<>();
    private final List<Frame> frames = new ArrayList<>();
    private final Map<Instance, Dimensions> spaces = new LinkedHashMap<>();
    private final Map<Instance, Frame> active = new LinkedHashMap<>();
    private long cells;

    BoundsSolver(List<JMethod> methods, Dimensions.Mode mode, CallGraph graph, int k,
                 int maxContexts, boolean trackFields) {
        this(methods, mode, graph, k, maxContexts, trackFields, false);
    }

    BoundsSolver(List<JMethod> methods, Dimensions.Mode mode, CallGraph graph, int k,
                 int maxContexts, boolean trackFields, boolean compilerClasspath) {
        this.graph = graph;
        this.k = k;
        Map<JMethod, CFG<Stmt>> cfgs = new LinkedHashMap<>();
        var builder = new CFGBuilder(AnalysisConfig.of(CFGBuilder.ID, "exception", null, "dump", false));
        for (var m : methods) {
            var cfg = builder.analyze(m.getIR());
            cfgs.put(m, cfg);
            bodies.put(m, new Body(cfg, graph));
        }

        var model = new JavaModel(cfgs.values(), compilerClasspath);
        var pointers = new PointerAnalysis(cfgs, graph, k, maxContexts, model);
        var plans = HeapPlan.select(pointers.solve(), graph != null, trackFields);
        if (trackFields) AccessPaths.plan(plans, pointers);
        plans.forEach((owner, plan) -> spaces.put(owner, new Dimensions(plan, mode, graph != null)));
        if (graph != null) Dimensions.connect(spaces);
    }

    private Frame frame(Instance instance) {
        Frame f = active.get(instance);
        if (f == null) {
            Body body = bodies.get(instance.cfg.getIR().getMethod());
            f = new Frame(body, instance, spaces.get(instance));
            long cost = f.live.cells;
            if (cost > 12_000_000L || (cells += cost) > 24_000_000L) throw new Budget("matrix-budget");
            active.put(instance, f);
            body.frames.add(f);
            frames.add(f);
        }
        return f;
    }

    Report solve(String note) {
        for (var owner : spaces.keySet()) {
            if (!owner.root) continue;
            Frame f = frame(owner);
            offer(f, f.body.cfg.getEntry(), f.initial(), JOIN_ONLY);
        }
        while (!queue.isEmpty()) {
            Point p = queue.remove();
            queued.remove(p);
            Frame f = p.frame;
            if (--f.remaining < 0) throw new Budget("iteration-budget");
            if (graph != null && p.stmt instanceof Invoke call && !f.instance.nullReceivers.contains(call)) {
                var links = f.calls.computeIfAbsent(call, site -> connect(p, site));
                for (Link link : links) {
                    Frame target = link.target;
                    offer(target, target.body.cfg.getEntry(),
                            link.binding.arguments(f.at(call), target.initial()), target.body.recursionDelay);
                }
            }
            propagateFailures(f, p.stmt);
            Stmt tail = f.body.branchAt.getOrDefault(p.stmt, p.stmt);
            for (CFGEdge<Stmt> e : f.body.cfg.getOutEdgesOf(tail)) {
                if (e.target() == f.body.cfg.getExit()) continue;
                Octagon next = successor(f, e);
                if (next == null) continue;
                if (graph != null && e.target() instanceof Return) {
                    Slot exit = f.exits.computeIfAbsent(e, ignored -> new Slot());
                    if (exit.update(next, f.body.recursionDelay))
                        for (Link link : f.callers) enqueue(link.site);
                } else {
                    offer(f, e.target(), next, f.dims.backEdges.contains(e) ? LOOP_DELAY : JOIN_ONLY);
                }
            }
        }
        // Refine in both directions without creating new contexts or call edges.
        for (Frame f : frames) narrow(f);
        for (int i = frames.size() - 1; i >= 0; i--) narrow(frames.get(i));
        if (graph != null) {
            var sizes = frames.stream().mapToInt(f -> f.live.peak).summaryStatistics();
            System.out.printf(Locale.ROOT, "Interprocedural k=%d: %d roots, %d pointer contexts, "
                    + "%d numeric contexts, %.2f mean / %d max peak dimensions, %d estimated DBM cells%n",
                    k, graph.roots.size(), spaces.size(), frames.size(), sizes.getAverage(),
                    frames.isEmpty() ? 0 : sizes.getMax(), cells);
        }
        return report(note, false);
    }

    private void enqueue(Point p) {
        if (queued.add(p)) queue.add(p);
    }

    private void offer(Frame f, Stmt s, Octagon incoming, int delay) {
        if (incoming == null) return;
        Slot slot = f.in.computeIfAbsent(s, ignored -> new Slot());
        if (!slot.update(incoming, delay)) return;
        enqueue(new Point(f, s));
    }

    // Handle pre-instruction failures separately from post-effect failures of
    // callees. In particular, an invocation can throw without ever returning.
    private void propagateFailures(Frame f, Stmt s) {
        var flow = f.instance.exceptions;
        if (flow.handlers(s).isEmpty() && !flow.escaping().contains(s)) return;
        Octagon before = f.at(s).relayout(f.live.transfer(s));
        for (Kind kind : flow.local(s))
            raise(f, s, kind, f.transfer.failure(s, kind, before));
        if (s instanceof Invoke call) {
            for (Link link : f.calls.getOrDefault(call, List.of())) {
                for (var e : link.target.failures.entrySet()) {
                    if (flow.route(s, e.getKey()) == null || e.getValue().fact == null) continue;
                    raise(f, s, e.getKey(), link.binding.unwind(before, e.getValue().fact));
                }
            }
        }
    }

    private void raise(Frame f, Stmt site, Kind kind, Octagon state) {
        if (state == null) return;
        var route = f.instance.exceptions.route(site, kind);
        for (Catch handler : route.handlers())
            offer(f, handler, state.relayout(f.live.input(handler)), HANDLER_DELAY);
        if (!route.escapes()) return;
        Slot slot = f.failures.computeIfAbsent(kind, ignored -> {
            long n = 2L * f.live.abruptExit.size();
            if ((cells += n * n) > 24_000_000L) throw new Budget("matrix-budget");
            return new Slot();
        });
        if (slot.update(state.relayout(f.live.abruptExit), f.body.recursionDelay))
            for (Link link : f.callers) enqueue(link.site);
    }

    private List<Link> connect(Point site, Invoke call) {
        Frame caller = site.frame;
        List<Link> links = new ArrayList<>();
        for (var edge : caller.instance.calls.get(call).targets()) {
            Frame target = frame(edge.owner());
            var binding = new CallBinding(caller.dims, call, target.dims, edge);
            Link link = new Link(site, target, binding);
            links.add(link);
            target.callers.add(link);
        }
        return links;
    }

    /** Side-effect free so that descending passes use exactly the same return semantics. */
    private Octagon successor(Frame caller, CFGEdge<Stmt> edge) {
        Body body = caller.body;
        Stmt s = body.callBefore.getOrDefault(edge.source(), edge.source());
        // Apply the pointer fixpoint in both ascending and descending passes,
        // including the folded call/if case where s is the call.
        if (caller.instance.blockedBranches.contains(edge) || caller.instance.nullReceivers.contains(s))
            return null;
        Octagon before = caller.at(s);
        if (before == null) return null;
        // A folded call/if consumes the result in the call's work layout.
        // Project only after branch refinement, before updating the target slot.
        Octagon out = transfer(caller, s, edge, before.relayout(caller.live.transfer(s)));
        return out == null ? null : out.relayout(caller.live.input(edge.target()));
    }

    private Octagon transfer(Frame caller, Stmt s, CFGEdge<Stmt> edge, Octagon before) {
        if (graph == null || !(s instanceof Invoke call) || caller.instance.model.enumResult(call) != null
                || JavaModel.arrayClone(call) != null)
            return caller.transfer.edge(edge, caller.transfer.statement(s, before));

        // An unknown target can return normally with any value. A known target
        // with no reachable Return contributes no normal successor yet.
        Octagon out = caller.instance.calls.get(call).opaque()
                ? caller.transfer.edge(edge, caller.transfer.statement(s, before)) : null;
        for (Link link : caller.calls.get(call)) {
            for (var e : link.target.exits.entrySet()) {
                Octagon exit = e.getValue().fact;
                if (exit == null) continue;
                Return ret = (Return) e.getKey().target();
                Octagon resumed = caller.transfer.edge(edge, link.binding.resume(before, ret, exit));
                out = out == null ? resumed : out.join(resumed);
            }
        }
        return out;
    }

    private void narrow(Frame f) {
        Stmt entry = f.body.cfg.getEntry();
        if (!f.instance.root && f.in.containsKey(entry)) {
            Octagon input = null;
            for (Link link : f.callers) {
                Octagon before = link.site.frame.at(link.site.stmt);
                if (before == null) continue;
                Octagon projected = link.binding.arguments(before, f.initial());
                input = input == null ? projected : input.join(projected);
            }
            f.in.get(entry).refine(input);
        }
        for (Stmt s : f.body.cfg.getIR()) {
            // A normal predecessor alone cannot narrow a handler. Keep the
            // sound ascending fixpoint at exceptional entries and exits.
            if (f.body.handlers.contains(s) || !f.in.containsKey(s)) continue;
            Octagon pred = null;
            for (CFGEdge<Stmt> e : f.body.cfg.getInEdgesOf(s)) {
                Octagon contribution = successor(f, e);
                pred = pred == null ? contribution : pred.join(contribution);
            }
            f.in.get(s).refine(pred);
        }
        f.exits.forEach((edge, exit) -> exit.refine(successor(f, edge)));
    }

    Report report(String reason, boolean failed) {
        List<Result> results = new ArrayList<>();
        List<Detail> details = new ArrayList<>();
        for (Body body : bodies.values()) {
            String note = reason != null ? reason : body.frames.isEmpty() ? "no-context"
                    : body.frames.stream().anyMatch(f -> f.live.truncated) ? "dimension-cap" : "-";
            for (Stmt s : body.cfg.getIR()) {
                ArrayAccess a = Dimensions.access(s);
                if (a == null) continue;
                // Clones have different DBM coordinates. Aggregate the two
                // necessary bounds directly instead of joining unlike matrices.
                long low = Long.MAX_VALUE, high = Long.MIN_VALUE;
                int dimensions = 0;
                if (!failed) for (Frame f : body.frames) {
                    Octagon fact = f.at(s);
                    long min = fact == null ? Long.MAX_VALUE : fact.range(a.getIndex()).low();
                    long upper = fact == null ? Long.MIN_VALUE : fact.upper(a.getIndex(), a.getBase(), false);
                    int size = f.live.input(s).size();
                    String localNote = reason != null ? reason : f.live.truncated ? "dimension-cap" : "-";
                    details.add(new Detail(result(body, s, a, min, upper, size, localNote, false),
                            graph == null ? "INTRA" : label(f.instance, k)));
                    low = Math.min(low, min);
                    high = Math.max(high, upper);
                    dimensions = Math.max(dimensions, size);
                }
                results.add(result(body, s, a, low, high, dimensions, note, failed));
            }
        }
        return new Report(results, details);
    }

    private static Result result(Body body, Stmt s, ArrayAccess a, long min, long rel,
                                 int dimensions, String note, boolean failed) {
        boolean reached = min != Long.MAX_VALUE;
        String status = failed ? "UNKNOWN" : body.frames.isEmpty() ? "NOT_COVERED"
                : !reached ? "UNREACHABLE"
                : min >= 0 && rel < 0 ? "SAFE" : "UNKNOWN";
        return new Result(body.cfg.getIR().getMethod().getSignature(), s.getLineNumber(),
                s.getIndex(), s instanceof LoadArray ? "read" : "write",
                a.getBase().getName(), a.getIndex().getName(), status,
                reached ? Long.toString(min) : "-", reached ? Long.toString(rel) : "-", dimensions, note);
    }
}
