import java.nio.file.Path;
import java.util.*;

/** Assertions over actual Tai-e output, including return-site matching and cloning. */
public class InterRegression extends Regression {
    private static Path dir;
    private static final List<String> BUGS = List.of("read", "descend", "passByValue",
            "unsafeDispatch", "wrongCheck", "changedParam", "wrapped", "library",
            "checkedLoad", "checkedStore", "otherArray");

    private static void concrete() {
        witness("read", () -> InterCases.mixed(new int[1]));
        witness("descend", () -> InterCases.deepBug(new int[1]));
        witness("passByValue", () -> InterCases.passByValue(new int[0], 0));
        witness("unsafeDispatch", () -> InterCases.unsafeDispatch(new int[1], new PastEnd()));
        witness("wrongCheck", () -> InterCases.wrongCheck(new int[2], 2));
        witness("changedParam", () -> InterCases.changedParam(new int[1], -1));
        witness("wrapped", () -> InterCases.wrapped(new int[1], Integer.MAX_VALUE));
        witness("library", () -> InterCases.library(new int[1]));
        witness("checkedLoad", () -> InterCases.afterRead(new int[0], 0));
        witness("checkedStore", () -> InterCases.afterFailingStore(new int[1]));
        witness("otherArray", () -> InterCases.otherArray(new int[1], new int[0], 0));
    }

    private static Map<String, String> statuses(String name, int size) throws Exception {
        var result = new LinkedHashMap<String, String>();
        var rows = rows(dir, name);
        check(rows.size() == size, "Access count: " + name + " " + rows.size());
        for (var r : rows) {
            if (r[6].equals("SAFE"))
                check(Long.parseLong(r[7]) >= 0 && Long.parseLong(r[8]) < 0, Arrays.toString(r));
            if (name.equals("inter-cap")) check(r[10].equals("intra-fallback:context-budget"), r[10]);
            else if (r[6].equals("NOT_COVERED")) {
                check(r[10].equals("no-context") && r[9].equals("0")
                        && r[7].equals("-") && r[8].equals("-"), Arrays.toString(r));
            } else check(r[10].equals("-"), r[10]);
            result.merge(method(r), r[6], (a, b) -> a + "," + b);
        }
        if (name.startsWith("inter-")) {
            for (String bug : BUGS) expect(result, "UNKNOWN", bug);
        }
        return result;
    }

    private static void verifyContext(int k) throws Exception {
        String name = "inter-k" + k;
        Map<String, String> status = statuses(name, 35);
        expect(status, "SAFE", "<init>", "reset", "put", "odd", "walk", "fromArray", "fromChoice",
                "fromLast", "mutual", "requireThenRead", "predicate", "clamp", "knownReceiver", "afterRead");
        expect(status, "UNREACHABLE", "afterThrow", "nonreturning", "same", "afterFailingStore");
        expect(status, "UNKNOWN", "dispatch", "mixedTargets");
        expect(status, k == 0 ? "UNKNOWN" : "SAFE", "increment", "loop");
        // Even with a merged half(x), 2*result <= x <= 2*result+1 survives return.
        expect(status, "SAFE,SAFE", "depth");
        var indices = rows(dir, name).stream().filter(r -> method(r).equals("depth"))
                .map(r -> r[7] + "," + r[8]).toList();
        check(indices.equals(List.of("0,-1", "5,-1")), "Wrong half results at k=" + k + ": " + indices);
        var details = rows(dir, name + ".contexts");
        var readers = details.stream().filter(r -> method(r).equals("read")).toList();
        if (k == 0) {
            check(readers.size() == 1 && readers.get(0)[6].equals("UNKNOWN"), "Merged read");
        } else {
            check(readers.size() == 2, "Missing read clone");
            check(readers.stream().map(r -> r[6]).sorted().toList().equals(List.of("SAFE", "UNKNOWN")),
                    "Context join must preserve the unsafe alternative");
            check(!readers.get(0)[11].equals(readers.get(1)[11]), "Read contexts must be distinct");
        }
        for (var r : details) {
            String context = r[11];
            if (k == 0) check(context.equals("*"), "K=0 should use one context");
            else check(context.split(" -> ").length <= k, "Oversized context " + context);
        }
        var deep = details.stream().filter(r -> method(r).equals("descend")).toList();
        check(deep.size() == k + 1, "Recursive call strings did not saturate at " + k);
        check(deep.stream().anyMatch(r -> r[6].equals("UNKNOWN")), "Lost a deep bug");
    }

    private static void verifyPruning() throws Exception {
        var status = statuses("pruning", 77);
        expect(status, "SAFE", "lengthGuard", "multiLengthGuard", "multipleUses", "singleUse", "opaqueArgs",
                "write", "parity");
        expect(status, "UNREACHABLE", "division", "remainder", "repeatedTest");
        expect(status, "UNKNOWN", "sideEffect", "evenBranch");
        witness("evenBranch", () -> PruneCases.evenBranch(new int[3]));
        int sequential = 0;
        for (var r : rows(dir, "pruning")) {
            switch (method(r)) {
                case "singleUse", "opaqueArgs" -> check(r[9].equals("1"), "Dead temporary: " + Arrays.toString(r));
                case "sequential" -> {
                    // Each index dies at its access. Only a.length survives to the last constant write.
                    String dimensions = ++sequential <= 64 ? "2" : "1";
                    check(r[6].equals("SAFE") && r[9].equals(dimensions) && r[10].equals("-"),
                            "Live dimension count: " + Arrays.toString(r));
                }
                case "lengthGuard", "multiLengthGuard" -> check(r[7].equals("0") && r[8].equals("-1"),
                        "Lost allocation guard: " + Arrays.toString(r));
                case "write" -> check(r[7].equals("3") && r[8].equals("-1"), "Lost actual: " + Arrays.toString(r));
            }
        }
        check(sequential == 65, "Missing sequential accesses");
    }

    public static void main(String[] args) throws Exception {
        dir = Path.of(args[0]);
        concrete();
        verifyPruning();
        for (int k = 0; k <= 3; k++) verifyContext(k);
        // Without scaled coordinates, half still needs three sites to separate its callers.
        expect(statuses("inter-octagon-k2", 35), "UNKNOWN,SAFE", "depth");
        expect(statuses("inter-octagon-k3", 35), "SAFE,SAFE", "depth");
        var intra = statuses("inter-off", 35);
        expect(intra, "UNKNOWN", "put", "odd", "predicate", "requireThenRead", "fromLast", "fromArray");
        check(intra.equals(statuses("inter-cap", 35)), "Exhaustion must not publish partial results");
        var closed = statuses("inter-closed", 35);
        expect(closed, "SAFE", "dispatch");
        expect(closed, "UNKNOWN", "unsafeDispatch", "mixedTargets");
        // PastEnd and NativeVersion have not been explicitly loaded here.
        var open = statuses("inter-open", 35);
        expect(open, "UNKNOWN", "dispatch", "unsafeDispatch", "mixedTargets");
        expect(open, "SAFE", "knownReceiver");
        var auto = statuses("entry-auto", 3);
        expect(auto, "SAFE", "write");
        expect(auto, "NOT_COVERED,NOT_COVERED", "other");
        check(rows(dir, "entry-auto.contexts").size() == 1, "No synthetic context for omitted methods");
        var all = statuses("entry-all", 3);
        expect(all, "UNKNOWN", "write");
        expect(all, "UNKNOWN,UNREACHABLE", "other");
        var selected = statuses("entry-other", 3);
        expect(selected, "NOT_COVERED", "write");
        expect(selected, "UNKNOWN,UNREACHABLE", "other");
        var multi = statuses("entry-multi", 3);
        expect(multi, "SAFE", "write");
        expect(multi, "UNKNOWN,UNREACHABLE", "other");
        var details = rows(dir, "entry-multi.contexts");
        check(details.size() == 3 && details.stream().filter(r -> r[11].equals("ROOT")).count() == 2,
                "Repeated names must not duplicate roots");
        System.out.println("PASS: 115 additional accesses, K=0..3, entries, dispatch, pruning, budget, 12 JVM witnesses");
    }
}
