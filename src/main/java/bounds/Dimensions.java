package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.type.PrimitiveType;
import pascal.taie.util.graph.Dominators;

import java.util.*;

import static bounds.PointerAnalysis.Instance;

/** Candidate coordinates for one method context, before liveness and per-point limits. */
final class Dimensions {
    enum Mode { INTERVAL, OCTAGON, SCALES, NO_STRIDE, FULL }

    record Dim(Var var, int factor) {}
    record Division(Var dividend, int divisor, Var result) {}

    // Leave room in long for signed bounds and path sums.
    static final int MAX_FACTOR = 4096;
    final Mode mode;
    final List<Dim> dims = new ArrayList<>();
    final Map<Var, Var> snapshots = new LinkedHashMap<>();
    final HeapPlan heap;
    final Map<If, Division> divisions = new HashMap<>();
    final Set<CFGEdge<Stmt>> backEdges = new HashSet<>();
    private final Map<Dim, Integer> indices = new HashMap<>();

    static boolean integer(Var v) {
        return v.getType() instanceof PrimitiveType t && t.asInt();
    }

    static Integer constant(Var v) {
        return v.isConst() && v.getConstValue() instanceof IntLiteral lit ? lit.getValue() : null;
    }

    static ArrayAccess access(Stmt s) {
        if (s instanceof LoadArray load) return load.getArrayAccess();
        if (s instanceof StoreArray store) return store.getArrayAccess();
        return null;
    }

    Dimensions(HeapPlan heap, Mode mode, boolean inter) {
        this.mode = mode;
        this.heap = heap;
        var cfg = heap.owner.cfg;
        IR ir = cfg.getIR();
        Set<Dim> extra = new LinkedHashSet<>();
        Set<Stmt> handlers = new HashSet<>();
        ir.getExceptionEntries().forEach(e -> handlers.add(e.handler()));
        boolean backwardJump = false;
        for (Stmt s : ir) {
            // SwitchStmt.getTargets() omits its default edge. Use the same
            // normal CFG as findLoops, including a default-only back edge.
            if (!backwardJump && s instanceof JumpStmt) {
                for (Stmt t : cfg.getSuccsOf(s))
                    if (t != cfg.getExit() && t.getIndex() <= s.getIndex()) backwardJump = true;
            }
            if (s instanceof Binary b && b.getRValue() instanceof ArithmeticExp a
                    && a.getOperator() == ArithmeticExp.Op.MUL) {
                addProduct(extra, a.getOperand1(), a.getOperand2());
                addProduct(extra, a.getOperand2(), a.getOperand1());
            }
            if (s instanceof If branch && !handlers.contains(s)) {
                // Only fold a division on the sole incoming edge. Both operands must still
                // denote their old values. Other shapes retain ordinary interval division.
                Set<Stmt> preds = cfg.getPredsOf(s);
                if (preds.size() != 1 || !(preds.iterator().next() instanceof Binary b)
                        || !(b.getRValue() instanceof ArithmeticExp a)
                        || a.getOperator() != ArithmeticExp.Op.DIV
                        || b.getLValue() == a.getOperand1()) continue;
                Integer k = constant(a.getOperand2());
                if (k == null || k <= 0 || !integer(b.getLValue())) continue;
                Var left = branch.getCondition().getOperand1(), right = branch.getCondition().getOperand2();
                if (left == b.getLValue() || right == b.getLValue()) {
                    divisions.put(branch, new Division(a.getOperand1(), k, b.getLValue()));
                    extra.add(new Dim(left == b.getLValue() ? right : left, k));
                }
            }
        }
        if (backwardJump) findLoops(cfg, extra);
        for (Var v : heap.locals) add(new Dim(v, 1));
        // Only the locations selected for this clone are materialized.
        for (Var v : heap.cells.values()) add(new Dim(v, 1));
        var paths = heap.paths;
        for (Var v : paths.variables()) add(new Dim(v, 1));
        int id = ir.getVars().size() + heap.cells.size() + paths.variables().size();
        if (inter) {
            for (Var p : ir.getParams()) {
                if (index(p) < 0 || !heap.reassigned.contains(p)) continue;
                Var frozen = new Var(ir.getMethod(), "@in_" + p.getIndex(), p.getType(), id++);
                snapshots.put(p, frozen);
                add(new Dim(frozen, 1));
            }
            for (Var v : paths.snapshots) {
                Var frozen = new Var(ir.getMethod(), "@in_" + v.getIndex(), v.getType(), id++);
                snapshots.put(v, frozen);
                add(new Dim(frozen, 1));
            }
            for (var entry : heap.cells.entrySet()) {
                var key = entry.getKey();
                Var v = entry.getValue();
                if (!snapshots.containsKey(v) && heap.owner.input(key) && heap.writes.contains(key) && index(v) >= 0) {
                    Var frozen = new Var(ir.getMethod(), "@in_" + v.getIndex(), v.getType(), id++);
                    snapshots.put(v, frozen);
                    add(new Dim(frozen, 1));
                }
            }
        }
        if (mode != Mode.INTERVAL && mode != Mode.OCTAGON) {
            for (Dim d : extra) {
                if (d.factor > 1 && d.factor <= MAX_FACTOR && index(d.var) >= 0) add(d);
            }
        }
    }

    private static void addProduct(Set<Dim> extra, Var x, Var y) {
        Integer c = constant(y);
        if (c != null && Math.abs((long) c) <= MAX_FACTOR) extra.add(new Dim(x, Math.abs(c)));
    }

    private void findLoops(CFG<Stmt> cfg, Set<Dim> extra) {
        var dom = new Dominators<>(cfg);
        Map<Stmt, Integer> order = new HashMap<>();
        for (Stmt s : dom.getReversePostOrder()) order.put(s, order.size());
        for (Stmt tail : cfg) {
            if (tail == cfg.getEntry()) continue;
            for (var edge : cfg.getOutEdgesOf(tail)) {
                Stmt head = edge.target();
                if (head == cfg.getExit()) continue;
                // Normal CFG traversal misses regions entered only via catch.
                // A non-increasing IR index still cuts every cycle there.
                if (!order.containsKey(tail)) {
                    if (head.getIndex() <= tail.getIndex()) backEdges.add(edge);
                    continue;
                }
                // A retreating edge in reverse postorder cuts even irreducible
                // cycles. Only natural loops qualify for stride inference.
                if (order.get(head) > order.get(tail)) continue;
                backEdges.add(edge);
                if (!dom.dominates(head, tail)) continue;
                if (mode != Mode.SCALES && mode != Mode.FULL) continue;
                Set<Stmt> loop = new LinkedHashSet<>();
                loop.add(head);
                Deque<Stmt> todo = new ArrayDeque<>();
                todo.add(tail);
                while (!todo.isEmpty()) {
                    Stmt s = todo.removeFirst();
                    if (order.containsKey(s) && loop.add(s)) todo.addAll(cfg.getPredsOf(s));
                }
                // These are candidates only. The solver still interprets every edge.
                List<Dim> steps = new ArrayList<>();
                for (Stmt s : loop) {
                    if (!(s instanceof Binary b) || !(b.getRValue() instanceof ArithmeticExp a)) continue;
                    boolean plus = a.getOperator() == ArithmeticExp.Op.ADD;
                    if (!plus && a.getOperator() != ArithmeticExp.Op.SUB) continue;
                    Var x = b.getLValue();
                    Integer step = x == a.getOperand1() ? constant(a.getOperand2())
                            : plus && x == a.getOperand2() ? constant(a.getOperand1()) : null;
                    if (step != null && step != 0 && step != Integer.MIN_VALUE)
                        steps.add(new Dim(x, Math.abs(step)));
                }
                for (Dim p : steps) for (Dim q : steps) {
                    if (p.var != q.var) extra.add(new Dim(p.var, q.factor / gcd(p.factor, q.factor)));
                }
            }
        }
    }

    private boolean add(Dim d) {
        if (indices.putIfAbsent(d, dims.size()) != null) return false;
        dims.add(d);
        return true;
    }

    // A Tai-e local is shared by the clones of its method. Its coordinate
    // in the dimension-selection graph must include the clone's space.
    private record Coordinate(Dimensions space, Var var) {}
    private record Scale(Coordinate coordinate, int factor) {}

    static void connect(Map<Instance, Dimensions> spaces) {
        if (spaces.values().stream().noneMatch(Dimensions::scaled)) return;
        Map<Coordinate, Set<Coordinate>> links = new HashMap<>();
        Deque<Scale> work = new ArrayDeque<>();
        for (var entry : spaces.entrySet()) {
            Dimensions space = entry.getValue();
            if (space.mode == Mode.INTERVAL || space.mode == Mode.OCTAGON) continue;
            space.dims.stream().filter(d -> d.factor > 1).forEach(d ->
                    work.addLast(new Scale(new Coordinate(space, d.var), d.factor)));
            space.snapshots.forEach((p, frozen) -> space.link(links, p, space, frozen));
            var owner = entry.getKey();
            var paths = space.heap.paths;
            paths.reads.forEach((load, v) -> space.link(links, load.getLValue(), space, v));
            paths.updates.values().forEach(updates -> {
                for (var u : updates) space.link(links, u.source(), space, u.target());
            });
            owner.accesses.forEach((s, access) -> {
                if (s instanceof LoadField load) {
                    for (var loc : access.locations())
                        space.link(links, load.getLValue(), space, space.heap.cells.get(loc));
                } else if (s instanceof StoreField store) {
                    space.heap.cells.forEach((loc, field) -> {
                        if (access.mayWrite(loc)) space.link(links, store.getRValue(), space, field);
                    });
                }
            });
            for (Stmt stmt : owner.cfg.getIR()) {
                if (stmt instanceof Copy copy) space.link(links, copy.getLValue(), space, copy.getRValue());
                if (stmt instanceof Unary u && u.getRValue() instanceof ArrayLengthExp len)
                    space.link(links, len.getBase(), space, u.getLValue());
            }
            owner.calls.forEach((call, edge) -> {
                List<Var> args = call.getInvokeExp().getArgs();
                for (var target : edge.targets()) {
                    var callee = spaces.get(target.owner());
                    IR ir = target.owner().cfg.getIR();
                    var flow = paths.flow(call, target.owner());
                    for (var b : flow.entry.bindings) space.link(links, b.from(), callee, b.to());
                    for (var b : flow.outputs) space.link(links, b.to(), callee, b.from());
                    for (var ret : flow.returns.values())
                        for (var b : ret.bindings) space.link(links, b.to(), callee, b.from());
                    callee.heap.cells.forEach((loc, v) -> {
                        if (callee.heap.carries(target, loc))
                            space.link(links, space.heap.cells.get(loc), callee, v);
                    });
                    for (int i = 0; i < args.size(); i++)
                        space.link(links, args.get(i), callee, ir.getParam(i));
                    if (call.getResult() != null) {
                        for (Var v : ir.getReturnVars()) space.link(links, call.getResult(), callee, v);
                    }
                }
            });
        }
        while (!work.isEmpty()) {
            Scale source = work.removeFirst();
            for (var dst : links.getOrDefault(source.coordinate, Set.of())) {
                if (dst.space.add(new Dim(dst.var, source.factor)))
                    work.addLast(new Scale(dst, source.factor));
            }
        }
    }

    private void link(Map<Coordinate, Set<Coordinate>> links, Var a, Dimensions other, Var b) {
        if (a == null || b == null || index(a) < 0 || other.index(b) < 0) return;
        var x = new Coordinate(this, a);
        var y = new Coordinate(other, b);
        links.computeIfAbsent(x, unused -> new LinkedHashSet<>()).add(y);
        links.computeIfAbsent(y, unused -> new LinkedHashSet<>()).add(x);
    }

    int index(Var v) { return indices.getOrDefault(new Dim(v, 1), -1); }

    static int gcd(int a, int b) {
        while (b != 0) {
            int rem = a % b;
            a = b;
            b = rem;
        }
        return a;
    }

    private boolean scaled() {
        return dims.stream().anyMatch(d -> d.factor > 1);
    }
}
