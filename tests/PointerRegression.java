import java.nio.file.Path;
import java.util.*;

/** Exercise reference fields and verify both sides of the A.push example. */
public class PointerRegression extends Regression {
    private static void concrete() {
        PointerCases.viaField();
        PointerCases.replace();
        PointerCases.throughStatic();
        PointerCases.selected();
        PointerCases.mixed(true);
        PointerCases.multi(false);
        PointerCases.weakReference(false);
        PointerCases.externalAlias(new A(), new A());
        for (int n : new int[]{0, 1, 2, 13, 101}) {
            PointerCases.chain(n);
            PointerCases.factory(n);
            PointerCases.drain(n);
        }
        witness("overflow", PointerCases::overflow);
        witness("alias", PointerCases::alias);
        witness("multi", () -> PointerCases.multi(true));
        witness("weakReference", () -> PointerCases.weakReference(true));
        A shared = new A();
        witness("externalAlias", () -> PointerCases.externalAlias(shared, shared));
        witness("repeated", PointerCases::repeated);
        witness("differentInstances", PointerCases::differentInstances);
        witness("arrayElement", PointerCases::arrayElement);
        witness("mixed", () -> PointerCases.mixed(false));
        witness("rebindArray", PointerCases::rebindArray);
    }

    private static Map<String, String> statuses(Path dir, String name) throws Exception {
        var result = new HashMap<String, String>();
        var lines = rows(dir, name);
        check(lines.size() == 17, "Access count " + name);
        for (var r : lines) {
            if (r[6].equals("SAFE"))
                check(Long.parseLong(r[7]) >= 0 && Long.parseLong(r[8]) < 0, Arrays.toString(r));
            String note = name.equals("pointers-cap") ? "intra-fallback:context-budget" : "-";
            check(r[10].equals(note), "Unexpected budget " + Arrays.toString(r));
            result.merge(method(r), r[6], (a, b) -> a + "," + b);
        }
        expect(result, "UNKNOWN", "put", "alias", "multi", "differentInstances", "mixed");
        for (var m : List.of("repeated", "arrayElement", "rebindArray"))
            check(result.get(m).endsWith(",UNKNOWN"), name + " lost bug in " + m);
        return result;
    }

    private static void verifyPush(Path dir) throws Exception {
        var client = rows(dir, "pointers-client.contexts");
        var open = rows(dir, "pointers-open.contexts");
        check(client.size() == 1 && open.size() == 1, "Unexpected entry contexts");
        var access = client.get(0);
        check(method(access).equals("put") && access[6].equals("SAFE")
                && access[7].equals("0") && access[8].equals("-10"), "Expected 0 <= index < 10");
        check(method(open.get(0)).equals("put") && open.get(0)[6].equals("UNKNOWN"),
                "An external A has no guaranteed buffer length or tail");
        var puts = rows(dir, "pointers.contexts").stream().filter(r -> method(r).equals("put")).toList();
        check(puts.size() == 13 && puts.stream().allMatch(r -> r[11].contains("<A: void push(int)>")),
                "Missing A.push edge");
        for (var name : List.of("viaField", "replace", "chain", "drain", "alias", "factory",
                "throughStatic", "multi", "weakReference", "externalAlias", "opaque", "overflow")) {
            var at = puts.stream().filter(r -> r[11].contains(" " + name + "(")).toList();
            if (name.equals("overflow")) {
                check(at.size() == 2 && at.stream().anyMatch(r -> r[6].equals("SAFE"))
                        && at.stream().anyMatch(r -> r[6].equals("UNKNOWN")
                        && r[7].equals("1") && r[8].equals("0")), "Lost the second push");
            } else {
                boolean bug = Set.of("weakReference", "externalAlias", "opaque").contains(name);
                check(at.size() == 1 && at.get(0)[6].equals(bug ? "UNKNOWN" : "SAFE"), name);
            }
        }
    }

    private static void stress(Path dir) throws Exception {
        var rows = rows(dir, "pointer-stress.contexts").stream()
                .filter(r -> r[0].startsWith("<ContextStress:")).toList();
        check(rows.stream().filter(r -> method(r).equals("use")).count() == 64, "Lost clients");
        check(rows.size() == 129 && rows.stream().allMatch(r -> r[6].equals("SAFE")
                && Integer.parseInt(r[9]) <= 6 && r[10].equals("-")), "Unrelated allocations entered the DBM");
        // Each call passes a definite queue. Even K=0 can use one coordinate
        // per formal field instead of allocating 64 separate data/tail pairs.
        var merged = rows(dir, "stress-merged.contexts").stream()
                .filter(r -> r[0].startsWith("<ContextStress:")).toList();
        check(merged.size() == 66 && merged.stream().allMatch(r -> r[6].equals("SAFE")
                && Integer.parseInt(r[9]) <= 6 && r[10].equals("-")), "Parameter sharing lost");
        var relay = rows(dir, "stress-relay.contexts").stream()
                .filter(r -> r[0].startsWith("<RelayStress:")).toList();
        check(relay.size() == 1 && method(relay.get(0)).equals("use"), "Expected one merged K=1 context");
        var use = relay.get(0);
        check(use[6].equals("SAFE") && use[7].equals("0") && use[8].equals("-1")
                && Integer.parseInt(use[9]) <= 4 && use[10].equals("-"), "K=1 relay lost index/length relation");
        // A single ambiguous edge disables grouping. Retain the truncation
        // test and ensure the cap does not leak into unrelated callers.
        var mixed = rows(dir, "stress-mixed.contexts").stream()
                .filter(r -> r[0].startsWith("<ContextStress:")).toList();
        check(mixed.size() == 66, "Missing mixed clients");
        for (var row : mixed) {
            if (method(row).equals("use"))
                check(row[6].equals("UNKNOWN") && row[10].equals("dimension-cap"), "Truncation lost");
            else
                check(row[6].equals("SAFE") && Integer.parseInt(row[9]) <= 6
                        && row[10].equals("-"), "Other callers' allocations returned to " + method(row));
        }
        for (int i = 1; i <= 64; i++) {
            int size = i;
            check(rows.stream().anyMatch(r -> r[11].contains(" client" + size + "()")
                    && Integer.parseInt(r[8]) == -size), "Wrong length at client " + i);
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        concrete();
        verifyPush(dir);
        var full = statuses(dir, "pointers");
        expect(full, "SAFE", "take", "chain", "selected", "throughStatic");
        expect(full, "SAFE,UNKNOWN", "repeated", "rebindArray");
        expect(full, "SAFE,SAFE,UNKNOWN", "arrayElement");
        expect(statuses(dir, "pointers-merged"), "SAFE,UNKNOWN", "rebindArray");
        statuses(dir, "pointers-cap");
        stress(dir);
        System.out.println("PASS: 17 pointer-suite accesses, 13 push contexts, 10 JVM witnesses, 64 clients");
    }
}
