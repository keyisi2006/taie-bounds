package bounds;

import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGBuilder;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.ir.exp.ArrayAccess;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JMethod;

import java.util.*;
import java.util.stream.Collectors;

/** One worklist over (method, suffix of call sites, statement). Null facts mean bottom. */
final class BoundsSolver {
    record Result(String method, int line, int statement, String kind, String array, String index,
                  String status, String lower, String relativeUpper, int dimensions, String note) {}
    record Detail(Result result, String context) {}
    record Report(List<Result> results, List<Detail> details) {}

    // CFG, coordinate selection and transfer functions are shared. Only dataflow facts
    // are cloned. No Tai-e instruction or Var is modified.
    private static final class Body {
        final CFG<Stmt> cfg;
        final Dimensions dims;
        final Transfer transfer;
        final Set<Stmt> handlers = new LinkedHashSet<>();
        final Map<Stmt, Stmt> branchAt = new HashMap<>();
        final Map<Stmt, Stmt> callBefore = new HashMap<>();
        final Map<List<Invoke>, Frame> frames = new LinkedHashMap<>();
        final boolean recursive;
        Octagon initial;

        Body(CFG<Stmt> cfg, Fields fields, Dimensions.Mode mode, CallGraph graph) {
            this.cfg = cfg;
            var ir = cfg.getIR();
            dims = new Dimensions(ir, cfg, mode, graph != null, fields);
            transfer = new Transfer(dims);
            recursive = graph != null && graph.recursive.contains(ir.getMethod());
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

        Octagon initial() {
            if (initial == null) {
                initial = Octagon.top(dims);
                for (var e : dims.snapshots.entrySet()) {
                    var p = e.getKey();
                    initial = initial.assign(e.getValue(), initial.range(p), p, 1, 0);
                }
            }
            return initial;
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
            if (fact != null && ++increases > delay) {
                raw = (raw == null ? fact : raw).widen(next);
                next = raw.copy().close();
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
        final List<Invoke> context;
        final Map<Stmt, Slot> in = new HashMap<>();
        // javac often funnels true/false or ternary values into one Return.
        // A separate slot per incoming edge retains the alternatives.
        final Map<CFGEdge<Stmt>, Slot> exits = new LinkedHashMap<>();
        final List<Link> callers = new ArrayList<>();
        final Map<Invoke, List<Link>> calls = new HashMap<>();
        final Set<Invoke> opaque = new HashSet<>();
        boolean root;
        int remaining;

        Frame(Body body, List<Invoke> context) {
            this.body = body;
            this.context = context;
            remaining = 200 * (body.cfg.getIR().getStmts().size() + 1);
        }

        Octagon at(Stmt s) {
            Slot slot = in.get(s);
            return slot == null ? null : body.dims.fields.before(s, slot.fact);
        }

        List<Invoke> push(Invoke site, int k) {
            if (k == 0) return List.of();
            var sites = new ArrayList<>(context);
            if (sites.size() == k) sites.remove(0);
            sites.add(site);
            return List.copyOf(sites);
        }

        String label(int k) {
            if (k == 0) return "*";
            if (context.isEmpty()) return "ROOT";
            return context.stream().map(s -> s.getContainer().getSignature()
                    + "@" + s.getIndex() + "(L" + s.getLineNumber() + ")")
                    .collect(Collectors.joining(" -> "));
        }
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
    private final int maxContexts;
    private long cells;

    BoundsSolver(List<JMethod> methods, Dimensions.Mode mode, CallGraph graph, int k,
                 int maxContexts, boolean trackFields) {
        this.graph = graph;
        this.k = k;
        this.maxContexts = maxContexts;
        Map<JMethod, CFG<Stmt>> cfgs = new LinkedHashMap<>();
        Map<JMethod, Fields> fields = new LinkedHashMap<>();
        var builder = new CFGBuilder(AnalysisConfig.of(CFGBuilder.ID, "exception", null, "dump", false));
        for (var m : methods) {
            var cfg = builder.analyze(m.getIR());
            cfgs.put(m, cfg);
            fields.put(m, new Fields(cfg, trackFields));
        }
        if (trackFields) Fields.plan(fields, graph);
        Map<JMethod, Dimensions> spaces = new LinkedHashMap<>();
        for (var m : methods) {
            Body body = new Body(cfgs.get(m), fields.get(m), mode, graph);
            bodies.put(m, body);
            spaces.put(m, body.dims);
        }
        if (graph != null) Dimensions.connect(spaces, graph);
    }

    private Frame frame(Body body, List<Invoke> context) {
        Frame f = body.frames.get(context);
        if (f == null) {
            if (frames.size() >= maxContexts) throw new Budget("context-budget");
            long n = 2L * body.dims.dims.size();
            long cost = n * n * (body.cfg.getIR().getStmts().size() + 1);
            if (cost > 12_000_000L || (cells += cost) > 24_000_000L) throw new Budget("matrix-budget");
            f = new Frame(body, context);
            body.frames.put(context, f);
            frames.add(f);
        }
        return f;
    }

    Report solve(String note) {
        for (var e : bodies.entrySet()) {
            if (graph != null && !graph.roots.contains(e.getKey())) continue;
            Frame f = frame(e.getValue(), List.of());
            f.root = true;
            offer(f, f.body.cfg.getEntry(), f.body.initial());
        }
        while (!queue.isEmpty()) {
            Point p = queue.remove();
            queued.remove(p);
            Frame f = p.frame;
            if (--f.remaining < 0) throw new Budget("iteration-budget");
            if (graph != null && p.stmt instanceof Invoke call) {
                var links = f.calls.computeIfAbsent(call, site -> connect(p, site));
                for (Link link : links) {
                    Frame target = link.target;
                    offer(target, target.body.cfg.getEntry(),
                            link.binding.arguments(f.at(call), target.body.initial()));
                }
            }
            Stmt tail = f.body.branchAt.getOrDefault(p.stmt, p.stmt);
            for (CFGEdge<Stmt> e : f.body.cfg.getOutEdgesOf(tail)) {
                if (e.target() == f.body.cfg.getExit()) continue;
                Octagon next = successor(f, e);
                if (next == null) continue;
                if (graph != null && e.target() instanceof Return) {
                    Slot exit = f.exits.computeIfAbsent(e, ignored -> new Slot());
                    if (exit.update(next, f.body.recursive ? 3 : Integer.MAX_VALUE))
                        for (Link link : f.callers) enqueue(link.site);
                } else {
                    offer(f, e.target(), next);
                }
            }
        }
        // Refine in both directions without creating new contexts or call edges.
        for (Frame f : frames) narrow(f);
        for (int i = frames.size() - 1; i >= 0; i--) narrow(frames.get(i));
        if (graph != null) {
            long opaque = frames.stream().mapToLong(f -> f.opaque.size()).sum();
            System.out.printf("Interprocedural k=%d: %d roots, %d method contexts, %d sites with opaque targets%n",
                    k, graph.roots.size(), frames.size(), opaque);
        }
        return report(note, false);
    }

    private void enqueue(Point p) {
        if (queued.add(p)) queue.add(p);
    }

    private void offer(Frame f, Stmt s, Octagon incoming) {
        if (incoming == null) return;
        Slot slot = f.in.computeIfAbsent(s, ignored -> new Slot());
        boolean first = slot.fact == null;
        boolean entry = s == f.body.cfg.getEntry();
        int delay = f.body.dims.headers.contains(s) ? 1
                : entry && f.body.recursive ? 3 : Integer.MAX_VALUE;
        if (!slot.update(incoming, delay)) return;
        enqueue(new Point(f, s));
        if (first && entry) {
            // Normal CFGs omit exceptional edges. Seed handlers independently of
            // the normal predecessor facts, including after a nonreturning call.
            for (Stmt handler : f.body.handlers) offer(f, handler, Octagon.top(f.body.dims).havoc());
        }
    }

    // Resolve e.g. this.advance() from the caller's new Queue(...) when the
    // allocation can be traced through this clone's suffix of call sites.
    private CallGraph.Targets targets(Frame caller, Invoke call) {
        var possible = graph.targets(call);
        if (!(call.getInvokeExp() instanceof InvokeInstanceExp exp) || call.isSpecial()
                || possible.methods().isEmpty() || !possible.opaque() && possible.methods().size() == 1)
            return possible;
        Fields fields = caller.body.dims.fields;
        Fields.Base base = fields.base(call, exp.getBase());
        for (int i = caller.context.size() - 1; i >= 0 && base.input(); i--) {
            Invoke site = caller.context.get(i);
            var arg = Fields.actual(fields.ir, site, base.ref());
            fields = bodies.get(site.getContainer()).dims.fields;
            base = fields.base(site, arg);
        }
        if (base.site() instanceof New n && n.getRValue() instanceof NewInstance a) {
            var impl = World.get().getClassHierarchy().dispatch(a.getType().getJClass(), call.getMethodRef());
            if (impl != null && possible.methods().contains(impl))
                return new CallGraph.Targets(List.of(impl), false);
        }
        return possible;
    }

    private List<Link> connect(Point site, Invoke call) {
        Frame caller = site.frame;
        List<Invoke> context = caller.push(call, k);
        List<Link> links = new ArrayList<>();
        var targets = targets(caller, call);
        if (targets.opaque()) caller.opaque.add(call);
        for (var method : targets.methods()) {
            Frame target = frame(bodies.get(method), context);
            var binding = new CallBinding(caller.body.dims, call, target.body.dims);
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
        Octagon before = caller.at(s);
        if (before == null) return null;
        if (graph == null || !(s instanceof Invoke call))
            return body.transfer.edge(edge, body.transfer.statement(s, before));

        // An unknown target can return normally with any value. A known target
        // with no reachable Return contributes no normal successor yet.
        Octagon out = caller.opaque.contains(call)
                ? body.transfer.edge(edge, body.transfer.statement(s, before)) : null;
        for (Link link : caller.calls.get(call)) {
            for (var e : link.target.exits.entrySet()) {
                Octagon exit = e.getValue().fact;
                if (exit == null) continue;
                Return ret = (Return) e.getKey().target();
                Octagon resumed = body.transfer.edge(edge, link.binding.resume(before, ret, exit));
                out = out == null ? resumed : out.join(resumed);
            }
        }
        return out;
    }

    private void narrow(Frame f) {
        Stmt entry = f.body.cfg.getEntry();
        if (!f.root && f.in.containsKey(entry)) {
            Octagon input = null;
            for (Link link : f.callers) {
                Octagon before = link.site.frame.at(link.site.stmt);
                if (before == null) continue;
                Octagon projected = link.binding.arguments(before, f.body.initial());
                input = input == null ? projected : input.join(projected);
            }
            f.in.get(entry).refine(input);
        }
        for (Stmt s : f.body.cfg.getIR()) {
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
                    : body.dims.truncated ? "dimension-cap" : "-";
            for (Stmt s : body.cfg.getIR()) {
                ArrayAccess a = Dimensions.access(s);
                if (a == null) continue;
                Octagon combined = null;
                if (!failed) for (Frame f : body.frames.values()) {
                    Octagon fact = f.at(s);
                    combined = combined == null ? fact : combined.join(fact);
                    details.add(new Detail(result(body, s, a, fact, note, false),
                            graph == null ? "INTRA" : f.label(k)));
                }
                results.add(result(body, s, a, combined, note, failed));
            }
        }
        return new Report(results, details);
    }

    private static Result result(Body body, Stmt s, ArrayAccess a, Octagon fact, String note, boolean failed) {
        String status, lower = "-", upper = "-";
        if (failed) {
            status = "UNKNOWN";
        } else if (fact == null) {
            status = "UNREACHABLE";
        } else {
            long min = fact.range(a.getIndex()).low();
            long rel = fact.upper(a.getIndex(), a.getBase(), false);
            lower = Long.toString(min);
            upper = Long.toString(rel);
            status = min >= 0 && rel < 0 ? "SAFE" : "UNKNOWN";
        }
        return new Result(body.cfg.getIR().getMethod().getSignature(), s.getLineNumber(),
                s.getIndex(), s instanceof LoadArray ? "read" : "write",
                a.getBase().getName(), a.getIndex().getName(), status, lower, upper,
                body.dims.dims.size(), note);
    }
}
