package bounds;

import pascal.taie.analysis.graph.cfg.CFG;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.PrimitiveType;
import pascal.taie.util.graph.Dominators;

import java.util.*;

/** The same signed coordinates and reduction groups are shared by one method's facts. */
final class Dimensions {
    enum Mode { INTERVAL, OCTAGON, SCALES, NO_STRIDE, FULL }

    record Dim(Var var, int factor) {}
    record Division(Var dividend, int divisor, Var result) {}
    record Cell(int row, int col, int factor) {}
    private record Direction(int x, int a, int y, int b) {}

    // Caps limit matrix size and leave ample room in long for signed bounds and path sums.
    static final int MAX_FACTOR = 4096;
    private static final int MAX_DIMS = 48;
    final Mode mode;
    final List<Dim> dims = new ArrayList<>();
    final List<List<Cell>> groups;
    final Map<If, Division> divisions = new HashMap<>();
    final Set<Stmt> headers = new HashSet<>();
    final boolean truncated;
    private final Map<Dim, Integer> nodes = new HashMap<>();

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

    Dimensions(IR ir, CFG<Stmt> cfg, Mode mode) {
        this.mode = mode;
        Set<Var> relevant = new LinkedHashSet<>();
        Map<Var, Set<Var>> sources = new HashMap<>();
        Set<Dim> extra = new LinkedHashSet<>();
        Set<Stmt> handlers = new HashSet<>();
        ir.getExceptionEntries().forEach(e -> handlers.add(e.handler()));
        for (Stmt s : ir) {
            ArrayAccess access = access(s);
            if (access != null) {
                relevant.add(access.getBase());
                relevant.add(access.getIndex());
            }
            if (s instanceof DefinitionStmt<?, ?> def && def.getLValue() instanceof Var v) {
                Set<Var> deps = sources.computeIfAbsent(v, ignored -> new LinkedHashSet<>());
                for (RValue use : s.getUses()) if (use instanceof Var u) deps.add(u);
                if (def.getRValue() instanceof ArithmeticExp a && a.getOperator() == ArithmeticExp.Op.MUL) {
                    addProduct(extra, a.getOperand1(), a.getOperand2());
                    addProduct(extra, a.getOperand2(), a.getOperand1());
                }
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
        for (Stmt s : ir) {
            if (s instanceof If || s instanceof SwitchStmt) {
                for (RValue use : s.getUses()) if (use instanceof Var u) relevant.add(u);
            }
        }
        Deque<Var> queue = new ArrayDeque<>(relevant);
        while (!queue.isEmpty()) {
            for (Var u : sources.getOrDefault(queue.removeFirst(), Set.of())) {
                if (relevant.add(u)) queue.addLast(u);
            }
        }
        findLoops(cfg, extra);
        for (Var v : relevant) {
            if (!v.isConst() && (integer(v) || v.getType() instanceof ArrayType)) add(new Dim(v, 1));
        }
        if (mode != Mode.INTERVAL && mode != Mode.OCTAGON) {
            for (Dim d : extra) {
                if (d.factor > 1 && d.factor <= MAX_FACTOR && node(d.var) >= 0) add(d);
            }
        }
        truncated = dims.size() > MAX_DIMS;
        if (truncated) {
            dims.subList(MAX_DIMS, dims.size()).clear();
            nodes.entrySet().removeIf(e -> e.getValue() >= 2 * MAX_DIMS);
        }
        groups = makeGroups();
    }

    private static void addProduct(Set<Dim> extra, Var x, Var y) {
        Integer c = constant(y);
        if (c != null && Math.abs((long) c) <= MAX_FACTOR) extra.add(new Dim(x, Math.abs(c)));
    }

    private void findLoops(CFG<Stmt> cfg, Set<Dim> extra) {
        var dom = new Dominators<>(cfg);
        Set<Stmt> reachable = new HashSet<>();
        for (Stmt s : dom.getReversePostOrder()) reachable.add(s);
        for (Stmt tail : cfg) {
            if (tail == cfg.getEntry()) continue;
            for (Stmt head : cfg.getSuccsOf(tail)) {
                if (head == cfg.getExit()) continue;
                // Also cut backward edges of irreducible cycles and handler-only regions.
                if (head.getIndex() <= tail.getIndex()) headers.add(head);
                if (!reachable.contains(head) || !reachable.contains(tail) || !dom.dominates(head, tail)) continue;
                headers.add(head);
                if (mode != Mode.SCALES && mode != Mode.FULL) continue;
                Set<Stmt> loop = new LinkedHashSet<>();
                loop.add(head);
                Deque<Stmt> todo = new ArrayDeque<>();
                todo.add(tail);
                while (!todo.isEmpty()) {
                    Stmt s = todo.removeFirst();
                    if (reachable.contains(s) && loop.add(s)) todo.addAll(cfg.getPredsOf(s));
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

    private void add(Dim d) {
        if (nodes.putIfAbsent(d, dims.size() * 2) == null) dims.add(d);
    }

    int node(Var v) { return node(v, 1); }

    int node(Var v, int factor) {
        return nodes.getOrDefault(new Dim(v, factor), -1);
    }

    Dim dim(int node) { return dims.get(node / 2); }

    int coefficient(int i) { return (i & 1) == 0 ? dim(i).factor : -dim(i).factor; }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int rem = a % b;
            a = b;
            b = rem;
        }
        return a;
    }

    private List<List<Cell>> makeGroups() {
        if (mode == Mode.INTERVAL || mode == Mode.OCTAGON) return List.of();
        Map<Direction, List<Cell>> buckets = new LinkedHashMap<>();
        for (int i = 0; i < 2 * dims.size(); i++) for (int j = 0; j < 2 * dims.size(); j++) {
            if (i == j || (mode == Mode.SCALES && j != (i ^ 1))) continue;
            int x = dim(i).var.getIndex(), y = dim(j).var.getIndex();
            int a = coefficient(i), b = -coefficient(j);
            if (x == y) {
                a += b;
                b = 0;
                y = -1;
            } else if (x > y) {
                // Coherence supplies the same bound at [bar(j)][bar(i)].
                continue;
            }
            int g = gcd(Math.abs(a), Math.abs(b));
            if (g == 0) continue;
            Direction key = new Direction(x, a / g, y, b / g);
            buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new Cell(i, j, g));
        }
        return buckets.values().stream()
                .filter(cells -> cells.stream().anyMatch(c -> c.factor != cells.get(0).factor)).toList();
    }
}
