import java.nio.file.Path;
import java.util.*;

/** End-to-end checks for mutable fields, with concrete JVM executions. */
public class FieldRegression extends Regression {
    private static void concrete() {
        for (int n : new int[]{0, 1, 2, 7, 127}) {
            FieldCases.session(n);
            FieldCases.wrap(n);
            FieldCases.drain(n);
            FieldCases.conditional(n, true);
            FieldCases.conditional(n, false);
            FieldCases.external(new IntQueue(n));
        }
        FieldCases.factory(1);
        FieldCases.factory(1000);
        witness("put", FieldCases::overflow);
        witness("independent", FieldCases::independent);
        witness("afterAlias", FieldCases::afterAlias);
        IntQueue shared = new IntQueue(1);
        witness("parameter", () -> FieldCases.parameter(shared, shared));
        witness("global", FieldCases::global);
        witness("resize", FieldCases::resize);
        witness("joined", () -> FieldCases.joined(true));
        witness("throughHelper", () -> FieldCases.throughHelper(shared, shared));
        witness("reuseSite", FieldCases::reuseSite);
        witness("reserve", () -> FieldCases.reserve(2));
        witness("triggerCall", InitChecks::triggerCall);
        witness("triggerRead", InitChecks::triggerRead);
        witness("triggerNew", InitChecks::triggerNew);
        InitChecks.repeated();
    }

    private static Map<String, String> statuses(Path dir, String name) throws Exception {
        var result = new HashMap<String, String>();
        var rows = rows(dir, name);
        check(rows.size() == 25, name + " access count " + rows.size());
        for (var row : rows) {
            if (row[6].equals("SAFE"))
                check(Long.parseLong(row[7]) >= 0 && Long.parseLong(row[8]) < 0, Arrays.toString(row));
            check(row[10].equals("-"), "Unexpected fallback " + Arrays.toString(row));
            result.merge(method(row), row[6], (a, b) -> a + "," + b);
        }
        expect(result, "UNKNOWN", "put", "afterAlias", "parameter", "joined", "throughHelper",
                "opaque", "triggerCall", "triggerRead", "triggerNew");
        for (String m : List.of("global", "independent", "resize", "reuseSite", "reserve"))
            check(result.get(m).endsWith(",UNKNOWN"), "Lost a concrete bug in " + m + " for " + name);
        return result;
    }

    private static void context(List<String[]> rows, String caller, String callee, String... expected) {
        var actual = rows.stream().filter(r -> method(r).equals(callee) && r[11].contains(" " + caller + "("))
                .map(r -> r[6] + "/" + r[7] + "/" + r[8]).sorted().toList();
        check(actual.equals(List.of(expected)), caller + " -> " + callee + ": " + actual);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        concrete();
        var full = statuses(dir, "fields");
        expect(full, "SAFE", "external", "factory", "conditional", "take", "circular", "repeated");
        expect(full, "SAFE,UNKNOWN", "independent", "global", "resize", "reuseSite", "reserve");
        var details = rows(dir, "fields.contexts");
        for (String method : List.of("put", "take")) {
            context(details, "session", method, "SAFE/0/-2", "SAFE/1/-1");
            context(details, "drain", method, "SAFE/0/-1");
        }
        context(details, "overflow", "put", "SAFE/0/-1", "UNKNOWN/1/0");
        var session = rows(dir, "fields-session.contexts");
        check(session.size() == 4 && session.stream().allMatch(r -> r[6].equals("SAFE")),
                "Each access of the well-formed client should be safe");

        var off = statuses(dir, "fields-off");
        check(off.values().stream().allMatch(s -> s.matches("UNKNOWN(,UNKNOWN)*")), "Field ablation");
        expect(statuses(dir, "fields-octagon"), "UNKNOWN", "factory");
        var intra = statuses(dir, "fields-intra");
        expect(intra, "SAFE", "external", "repeated");
        expect(intra, "UNKNOWN", "take", "factory");
        expect(statuses(dir, "fields-all"), "UNKNOWN", "take", "circular");
        var merged = statuses(dir, "fields-merged");
        expect(merged, "UNKNOWN", "take");
        expect(merged, "SAFE", "circular", "factory");
        expect(merged, "SAFE,UNKNOWN", "independent", "resize", "reserve", "reuseSite");
        System.out.println("PASS: 25 field accesses, aliases, loops, implicit initialization, 13 JVM witnesses");
    }
}
