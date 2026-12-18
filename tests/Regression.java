import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** End-to-end checks on per-access results, plus concrete witnesses for the nine bugs. */
public class Regression {
    static final Set<String> BUGS = Set.of("onePast", "pre", "startZero", "skip", "oneMore",
            "empty", "overflow", "chainBad", "twoHopsBad");

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void witness(String method, Runnable call) {
        try {
            call.run();
        } catch (ArrayIndexOutOfBoundsException expected) {
            return;
        }
        throw new AssertionError("Missing witness for " + method);
    }

    static void witnesses() {
        witness("onePast", () -> BoundsDesign.onePast(new int[0], 0, 0, 0));
        witness("pre", () -> BoundsDesign.pre(new int[1], 0, 0, 0));
        witness("startZero", () -> BoundsDesign.startZero(new int[4], 0, 0, 0));
        witness("skip", () -> BoundsDesign.skip(new int[5], 2, 0, 0));
        witness("oneMore", () -> BoundsDesign.oneMore(new int[2], 0, 0, 0));
        witness("empty", () -> BoundsDesign.empty(new int[0], 0, 0, 0));
        witness("overflow", () -> BoundsDesign.overflow(new int[1], Integer.MAX_VALUE, 0, 0));
        witness("chainBad", () -> BoundsDesign.chainBad(new int[4], 4, 1, 1));
        witness("twoHopsBad", () -> BoundsDesign.twoHopsBad(new int[2], 1, 0, 0));
    }

    static void expect(Map<String, String> actual, String status, String... methods) {
        for (String method : methods) {
            check(status.equals(actual.get(method)), method + " expected " + status + " got " + actual.get(method));
        }
    }

    static List<String[]> rows(Path dir, String name) throws Exception {
        var lines = Files.readAllLines(dir.resolve(name + ".tsv"));
        return lines.stream().skip(1).map(line -> line.split("\t")).toList();
    }

    static String method(String[] columns) {
        String sig = columns[0];
        int paren = sig.indexOf('(');
        return sig.substring(sig.lastIndexOf(' ', paren) + 1, paren);
    }

    static void verify(Path dir, String mode, int proved) throws Exception {
        List<String> rows = Files.readAllLines(dir.resolve(mode + ".tsv"));
        Map<String, String> design = new HashMap<>(), edges = new HashMap<>();
        for (String line : rows.subList(1, rows.size())) {
            String[] columns = line.split("\t");
            String sig = columns[0];
            String method = sig.substring(sig.lastIndexOf(' ', sig.indexOf('(')) + 1, sig.indexOf('('));
            String status = columns[6];
            if (status.equals("SAFE")) {
                check(Long.parseLong(columns[7]) >= 0 && Long.parseLong(columns[8]) < 0, line);
            }
            check(columns[10].equals("-"), "Unexpected resource cap: " + line);
            var dest = sig.startsWith("<BoundsDesign:") ? design : edges;
            dest.merge(method, status, (left, right) -> left + "," + right);
        }
        check(rows.size() == 48 && design.size() == 25 && edges.size() == 16, "Missing or duplicate access");
        for (String m : BUGS) expect(design, "UNKNOWN", m);
        expect(design, "UNKNOWN", "threeVars", "sum", "parity");
        long count = design.values().stream().filter(s -> s.equals("SAFE") || s.equals("SAFE,SAFE")).count();
        check(count == proved, mode + " proved " + count + " / 16, expected " + proved + ": " + design);
        System.out.println(mode + " proved " + count + " / 16 safe methods");
        if (!mode.equals("interval")) {
            expect(design, "SAFE", "linear", "reverse", "guarded", "post");
            expect(design, "SAFE,SAFE", "copy");
        }
        if (mode.equals("scales")) expect(design, "UNKNOWN", "chain", "twoHops");
        if (mode.equals("no-stride")) {
            expect(design, "SAFE", "chain");
            expect(design, "UNKNOWN", "twoHops");
        }
        if (mode.equals("full")) {
            expect(design, "SAFE", "fixed", "branch", "reset", "odd", "nonEmpty", "chain", "twoHops", "coprime");
            expect(edges, "SAFE", "allocate", "alias", "instance", "indexAfterLoop");
            expect(edges, "SAFE,SAFE", "nested");
            expect(edges, "SAFE,UNKNOWN", "constants", "readOld", "handler", "selected");
            expect(edges, "UNKNOWN", "wrap", "rebind", "staleLength", "sign", "unknownCall", "staleDivision");
            expect(edges, "UNREACHABLE", "dead");
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        witnesses();
        verify(dir, "interval", 0);
        verify(dir, "octagon", 5);
        verify(dir, "scales", 11);
        verify(dir, "no-stride", 12);
        verify(dir, "full", 13);
        System.out.println("PASS: 47 accesses, 5 modes, 9 JVM witnesses");
    }
}
