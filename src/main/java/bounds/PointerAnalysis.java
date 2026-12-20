package bounds;

import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JField;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ClassType;
import pascal.taie.language.type.IntType;
import pascal.taie.language.type.ReferenceType;

import java.util.*;

import static bounds.ExceptionFlow.Kind;
import static bounds.PointsTo.*;

/**
 * Stage 1. Adapted from the worklist, heap / local call split and return
 * summaries of A5's CombinedSolver. All numeric branches are feasible here.
 * Only the resolved accesses and call edges survive into the numeric phase.
 */
final class PointerAnalysis {
    private record MethodInstance(JMethod method, List<Invoke> context) {}
    private record Node(Instance owner, Stmt stmt) {}
    // A merged callee may see allocations from many unrelated callers. Keep
    // each edge's own input footprint for numeric projection and pruning.
    record Target(Instance owner, Map<Var, Obj> exact, BitSet allocated) {
        // On return the same site might denote a new object. Never export a
        // path on the old instance as the latest instance's field in that case.
        Obj retained(Var formal) {
            Obj obj = exact.get(formal);
            return obj == null || owner.created.get(obj.id()) ? null : obj;
        }

        boolean input(HeapLoc loc) {
            return loc instanceof StaticField
                    || allocated.get(((InstanceField) loc).object().id());
        }

        boolean output(HeapLoc loc) {
            return input(loc)
                    || owner.created.get(((InstanceField) loc).object().id());
        }
    }
    record Calls(List<Target> targets, boolean opaque) {}

    static final class Instance {
        final CFG<Stmt> cfg;
        final JavaModel model;
        final List<Invoke> context;
        final Set<Stmt> barriers;
        final Map<Invoke, Calls> calls = new LinkedHashMap<>();
        final Map<FieldStmt<?, ?>, Access> accesses = new LinkedHashMap<>();
        final Set<New> repeated = new HashSet<>();
        final BitSet incoming = new BitSet();
        final BitSet created = new BitSet();
        final ExceptionFlow exceptions;
        final Set<CFGEdge<Stmt>> blockedBranches = new HashSet<>();
        final Set<Stmt> nullReceivers = new HashSet<>();
        boolean root;

        Instance(CFG<Stmt> cfg, List<Invoke> context, Set<Stmt> barriers, JavaModel model) {
            this.model = model;
            this.cfg = cfg;
            exceptions = new ExceptionFlow(cfg.getIR().getExceptionEntries());
            this.context = context;
            this.barriers = barriers;
        }

        List<Invoke> push(Invoke site, int k) {
            if (k == 0) return List.of();
            var next = new ArrayList<>(context);
            if (next.size() == k) next.remove(0);
            next.add(site);
            return List.copyOf(next);
        }

        boolean input(HeapLoc loc) {
            if (loc instanceof StaticField) return true;
            Obj obj = ((InstanceField) loc).object();
            return incoming.get(obj.id());
        }
    }

    private int nextId;
    private final Map<New, Obj> objects = new HashMap<>();
    private final Map<JMethod, CFG<Stmt>> cfgs;
    private final Map<JMethod, Set<Stmt>> barriers = new HashMap<>();
    private final JavaModel model;
    private final CallGraph graph;
    private final int k;
    private final int limit;
    private final Map<MethodInstance, Instance> instances = new LinkedHashMap<>();
    private final Map<Node, State> inStates = new HashMap<>();
    private final Map<Instance, Map<Kind, State>> thrown = new HashMap<>();
    private final Map<Instance, State> returns = new HashMap<>();
    private final Map<Instance, Set<Node>> callers = new HashMap<>();
    private final Deque<Node> worklist = new ArrayDeque<>();
    private final Set<Node> queued = new HashSet<>();

    PointerAnalysis(Map<JMethod, CFG<Stmt>> cfgs, CallGraph graph, int k, int limit, JavaModel model) {
        this.model = model;
        this.cfgs = cfgs;
        this.graph = graph;
        this.k = k;
        this.limit = limit;
    }

    // Consult the final flow-sensitive reference state only during planning.
    // Numeric frames retain the resulting alias decisions, not all these states.
    Access accessAt(Instance owner, Stmt site, Var base, JField field) {
        State state = inStates.get(new Node(owner, site));
        return state == null ? new Access(field, List.of()) : state.access(base, field);
    }

    // Passing or returning a reference does not dereference it. In particular,
    // a single non-null alternative in the may-set cannot eliminate null.
    Access bindingAccess(Instance owner, Stmt site, Var base, JField field) {
        State state = inStates.get(new Node(owner, site));
        if (state == null || state.read(base).nullable())
            return new Access(field, List.of());
        return state.access(base, field);
    }

    Collection<Instance> solve() {
        for (var method : cfgs.keySet()) {
            if (graph != null && !graph.roots.contains(method)) continue;
            Instance root = instance(method, List.of());
            root.root = true;
            State entry = new State();
            var ir = method.getIR();
            if (ir.getThis() != null) entry.parameter(new Obj(null, ir.getThis(), nextId++), false);
            for (Var p : ir.getParams()) {
                if (p.getType() instanceof ClassType) entry.parameter(new Obj(null, p, nextId++), true);
            }
            offer(new Node(root, root.cfg.getEntry()), entry);
        }
        while (!worklist.isEmpty()) {
            Node node = worklist.removeFirst();
            queued.remove(node);
            Instance owner = node.owner;
            Stmt s = node.stmt;
            State input = inStates.get(node);
            if (owner.barriers.contains(s)) {
                input = input.copy();
                input.invalidateHeap();
            }
            if (s instanceof Return ret) {
                Refs result = ret.getValue() != null && ret.getValue().getType() instanceof ReferenceType
                        ? input.read(ret.getValue()) : Refs.TOP;
                publish(owner, input, result, null);
                continue;
            }
            if (s instanceof Throw t) {
                if (owner.exceptions.needed()) explicit(node, input, t.getExceptionRef());
                continue;
            }
            Var base = ExceptionFlow.dereferenced(s);
            if (base != null) {
                if (input.read(base).nullable() && owner.exceptions.needed())
                    raise(node, input.assumeNull(base, true), Kind.known("NullPointerException"), Refs.NON_NULL, true);
                input = input.assumeNull(base, false);
                if (input == null) {
                    owner.nullReceivers.add(s);
                    continue;
                }
                // Revisit a null or temporarily empty receiver once a merged
                // exit supplies an object visible to this caller.
                owner.nullReceivers.remove(s);
            }
            boolean safeCast = s instanceof Cast cast
                    && (input.read(cast.getRValue().getValue()).onlyNull() || model.safeCloneCast(cast));
            if (owner.exceptions.needed() && !safeCast) {
                for (Kind kind : ExceptionFlow.implicit(s, owner.barriers.contains(s), model))
                    raise(node, input, kind, Refs.NON_NULL, true);
            }
            State output = transfer(node, input);
            if (output == null) continue;
            if (s instanceof If test) {
                for (var edge : owner.cfg.getOutEdgesOf(s)) {
                    State refined = output.branch(test, edge.getKind() == CFGEdge.Kind.IF_TRUE);
                    if (refined == null) owner.blockedBranches.add(edge);
                    else {
                        owner.blockedBranches.remove(edge);
                        offer(new Node(owner, edge.target()), refined);
                    }
                }
            } else {
                for (Stmt next : owner.cfg.getSuccsOf(s))
                    if (next != owner.cfg.getExit()) offer(new Node(owner, next), output);
            }
        }
        for (var owner : instances.values()) {
            State entry = inStates.get(new Node(owner, owner.cfg.getEntry()));
            owner.incoming.or(entry.allocated);
            State exit = returns.get(owner);
            if (exit != null) owner.created.or(exit.allocatedHere);
            for (State abrupt : thrown.getOrDefault(owner, Map.of()).values())
                owner.created.or(abrupt.allocatedHere);
        }
        return List.copyOf(instances.values());
    }

    private Instance instance(JMethod method, List<Invoke> context) {
        var key = new MethodInstance(method, context);
        Instance owner = instances.get(key);
        if (owner != null) return owner;
        if (instances.size() >= limit) throw new BoundsSolver.Budget("context-budget");
        var cfg = cfgs.get(method);
        owner = new Instance(cfg, context,
                barriers.computeIfAbsent(method, ignored -> ClassInitialization.barriers(cfg)), model);
        instances.put(key, owner);
        return owner;
    }

    private void enqueue(Node node) {
        if (queued.add(node)) worklist.addLast(node);
    }

    private void offer(Node node, State state) {
        State previous = inStates.get(node);
        // Published inputs are immutable. Straight-line integer code can share
        // one heap. Only a transfer that writes or a merge needs a private copy.
        if (previous == state) return;
        if (previous != null) {
            State merged = previous.copy();
            if (!merged.join(state)) return;
            state = merged;
        }
        inStates.put(node, state);
        // Discover new code before repeatedly circulating partial allocation
        // sets through already visited loops and shared call contexts.
        if (previous == null && queued.add(node)) worklist.addFirst(node);
        else enqueue(node);
    }

    private void publish(Instance owner, State state, Refs value, Kind kind) {
        State summary = state.heap();
        summary.allocatedHere.or(state.allocatedHere);
        // The two exit maps never mix return values and thrown references.
        summary.write(ReturnValue.INSTANCE, value);
        State previous = kind == null ? returns.putIfAbsent(owner, summary)
                : thrown.computeIfAbsent(owner, ignored -> new LinkedHashMap<>()).putIfAbsent(kind, summary);
        if (previous == null || previous.join(summary))
            callers.getOrDefault(owner, Set.of()).forEach(this::enqueue);
    }

    private void explicit(Node node, State in, Var operand) {
        Refs refs = in.read(operand);
        if (refs.nullable())
            raise(node, in.assumeNull(operand, true), Kind.known("NullPointerException"), Refs.NON_NULL, true);
        in = in.assumeNull(operand, false);
        if (in == null) return;
        for (Obj obj : refs.objects()) {
            Kind kind = obj.site() != null ? new Kind(((NewInstance) obj.site().getRValue()).getType(), true)
                    : operand.getType() instanceof ClassType c ? new Kind(c, false) : ExceptionFlow.any();
            raise(node, in, kind, new Refs(Set.of(obj), refs.latest(), false), true);
        }
    }

    private void raise(Node node, State state, Kind kind, Refs value, boolean direct) {
        var route = node.owner.exceptions.record(node.stmt, kind, direct);
        if (route == null) return;
        for (Catch handler : route.handlers()) {
            var caught = state.copy();
            caught.set(handler.getExceptionRef(), value);
            offer(new Node(node.owner, handler), caught);
        }
        if (route.escapes()) publish(node.owner, state, value, kind);
    }

    private State transfer(Node node, State in) {
        Stmt stmt = node.stmt;
        if (stmt instanceof Catch) return in; // exceptionRef was assigned on the incoming edge
        if (stmt instanceof Invoke call) return invoke(node, in, call);
        if (stmt instanceof New n && n.getRValue() instanceof NewInstance) {
            Obj obj = objects.computeIfAbsent(n, site -> new Obj(site, null, nextId++));
            if (in.count(obj) != Count.ZERO) node.owner.repeated.add(n);
            var out = in.copy();
            out.allocate(obj);
            return out;
        }
        if (stmt instanceof FieldStmt<?, ?> op) {
            var field = JavaModel.resolvedField(op);
            if (field == null) {
                var out = in.copy();
                if (op instanceof StoreField) out.invalidateHeap();
                else if (op instanceof LoadField load) out.set(load.getLValue(), Refs.TOP);
                return out;
            }
            Access access = in.access(op.getFieldAccess(), field);
            if (field.getType() == IntType.INT || field.getType() instanceof ArrayType)
                node.owner.accesses.put(op, access);
            if (field.getType() instanceof ReferenceType) {
                var out = in.copy();
                if (op instanceof StoreField store) out.store(access, in.read(store.getRValue()));
                else if (op instanceof LoadField load) out.set(load.getLValue(), in.load(access));
                return out;
            }
        }
        if (stmt.getDef().orElse(null) instanceof Var var && var.getType() instanceof ReferenceType) {
            // Object array elements, library constants and unsupported definitions
            // have unknown provenance. They must not retain the old local value.
            var out = in.copy();
            Refs refs = stmt instanceof New ? Refs.NON_NULL
                    : stmt instanceof AssignLiteral lit
                        ? (lit.getRValue() instanceof NullLiteral ? Refs.NULL : Refs.NON_NULL)
                    : stmt instanceof Copy copy ? in.read(copy.getRValue())
                    : stmt instanceof Cast cast ? in.read(cast.getRValue().getValue()) : Refs.TOP;
            out.set(var, refs);
            return out;
        }
        return in;
    }

    private State invoke(Node node, State in, Invoke call) {
        // The active-use barrier has already run. Array clones and
        // enum values create non-null arrays without changing the old heap.
        if (JavaModel.arrayClone(call) != null || model.enumResult(call) != null || JavaModel.exits(call)) {
            node.owner.calls.put(call, new Calls(List.of(), false));
            if (JavaModel.exits(call)) return null;
            if (call.getResult() == null || !(call.getResult().getType() instanceof ReferenceType)) return in;
            State out = in.copy();
            out.set(call.getResult(), Refs.NON_NULL);
            return out;
        }
        Map<JMethod, Refs> targets = new LinkedHashMap<>();
        boolean opaque = resolve(call, in, targets);
        State output = null;
        if (opaque) {
            output = in.copy();
            if (!objectConstructor(call)) {
                output.invalidateHeap();
                if (node.owner.exceptions.needed())
                    raise(node, output, ExceptionFlow.any(), Refs.NON_NULL, true);
            }
            if (call.getResult() != null) output.set(call.getResult(), Refs.TOP);
        }
        List<Target> callees = new ArrayList<>();
        for (var target : targets.entrySet()) {
            var callee = instance(target.getKey(), node.owner.push(call, k));
            var entry = in.heap();
            var ir = callee.cfg.getIR();
            Map<Var, Obj> exact = new LinkedHashMap<>();
            if (ir.getThis() != null)
                bindReference(entry, ir.getThis(), target.getValue(), exact);
            for (int i = 0; i < ir.getParams().size(); i++) {
                if (ir.getParam(i).getType() instanceof ReferenceType)
                    bindReference(entry, ir.getParam(i), in.read(call.getInvokeExp().getArg(i)), exact);
            }
            callees.add(new Target(callee, Map.copyOf(exact), in.allocated));
            callers.computeIfAbsent(callee, ignored -> new LinkedHashSet<>()).add(node);
            // A new protected caller of a shared clone can request more exit types
            // even when it contributes no new points-to facts.
            if (callee.exceptions.subscribe(node.owner.exceptions, call)) {
                for (Stmt s : callee.cfg) {
                    var prior = new Node(callee, s);
                    if (inStates.containsKey(prior)) enqueue(prior);
                }
            }
            offer(new Node(callee, callee.cfg.getEntry()), entry);
            for (var e : thrown.getOrDefault(callee, Map.of()).entrySet()) {
                State exit = e.getValue();
                State failed = in.resume(exit);
                raise(node, failed, e.getKey(), failed.visible(exit.read(ReturnValue.INSTANCE)), false);
            }
            State summary = returns.get(callee);
            if (summary == null) continue;
            State returned = in.resume(summary);
            if (call.getResult() != null && call.getResult().getType() instanceof ReferenceType)
                returned.set(call.getResult(), returned.visible(summary.read(ReturnValue.INSTANCE)));
            if (output == null) output = returned;
            else output.join(returned);
        }
        node.owner.calls.put(call, new Calls(List.copyOf(callees), opaque));
        return output;
    }

    // Record identity BEFORE joining calls into a shared context. A may-set
    // of size one alone does not distinguish two generations of one site.
    private static void bindReference(State entry, Var formal, Refs refs, Map<Var, Obj> exact) {
        entry.set(formal, refs);
        if (refs.unknown() || refs.nullable() || refs.objects().size() != 1) return;
        Obj obj = refs.objects().iterator().next();
        if (refs.latest() || entry.count(obj) == Count.ONE) exact.put(formal, obj);
    }

    static boolean objectConstructor(Invoke call) {
        return call.isSpecial() && call.getMethodRef().getName().equals("<init>")
                && call.getMethodRef().getDeclaringClass().getName().equals("java.lang.Object");
    }

    /** Partition known receiver objects by actual implementation. For an
     * external or unknown receiver retain CHA's open-world alternatives. */
    private boolean resolve(Invoke call, State in, Map<JMethod, Refs> targets) {
        if (graph == null || call.isDynamic()) return true;
        Refs receiver = call.getInvokeExp() instanceof InvokeInstanceExp exp
                ? in.read(exp.getBase()) : Refs.TOP;
        var possible = graph.targets(call);
        if (call.isStatic() || call.isSpecial() || receiver.unknown() || receiver.objects().isEmpty()) {
            for (var method : possible.methods()) targets.put(method, receiver);
            return possible.opaque();
        }
        var hierarchy = World.get().getClassHierarchy();
        boolean opaque = false;
        for (Obj obj : receiver.objects()) {
            Refs single = new Refs(Set.of(obj), receiver.latest(), false);
            if (obj.input()) {
                for (var impl : possible.methods()) targets.merge(impl, single, Refs::join);
                opaque |= possible.opaque();
            } else {
                var type = obj.site().getRValue().getType();
                var impl = type instanceof ClassType c && c.getJClass() == null
                        ? null : hierarchy.dispatch(type, call.getMethodRef());
                if (impl != null && cfgs.containsKey(impl)) targets.merge(impl, single, Refs::join);
                else opaque = true;
            }
        }
        return opaque;
    }
}
