package bounds;

import pascal.taie.ir.exp.Var;

import java.util.*;

import static bounds.Dimensions.*;

/** Compact signed DBM coordinates, shared by points with the same live set. */
final class Layout {
    static final int MAX_DIMS = 48;
    record Cell(int row, int col, int factor) {}
    private record Direction(int x, int a, int y, int b) {}

    final Dimensions plan;
    final List<Dim> dims;
    final List<List<Cell>> groups;
    private final Map<Dim, Integer> nodes = new HashMap<>();

    Layout(Dimensions plan, BitSet active) {
        this.plan = plan;
        // Candidate order puts array operands first and every base before its scales.
        dims = new ArrayList<>(Math.min(active.cardinality(), MAX_DIMS));
        for (int i = active.nextSetBit(0); i >= 0 && dims.size() < MAX_DIMS; i = active.nextSetBit(i + 1)) {
            Dim d = plan.dims.get(i);
            nodes.put(d, 2 * dims.size());
            dims.add(d);
        }
        groups = makeGroups();
    }

    int size() { return dims.size(); }

    int node(Var v) { return node(v, 1); }

    int node(Var v, int factor) { return nodes.getOrDefault(new Dim(v, factor), -1); }

    Dim dim(int node) { return dims.get(node / 2); }

    int coefficient(int i) { return (i & 1) == 0 ? dim(i).factor() : -dim(i).factor(); }

    private List<List<Cell>> makeGroups() {
        if (dims.stream().noneMatch(d -> d.factor() > 1)) return List.of();
        Map<Direction, List<Cell>> buckets = new LinkedHashMap<>();
        for (int i = 0; i < 2 * dims.size(); i++) for (int j = 0; j < 2 * dims.size(); j++) {
            if (i == j || (plan.mode == Mode.SCALES && j != (i ^ 1))) continue;
            int x = dim(i).var().getIndex(), y = dim(j).var().getIndex();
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
