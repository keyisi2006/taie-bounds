import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Stage 2 alone must prove stable paths without hiding real alias bugs. */
public class PathRegression extends Regression {
    private static void checkImport(Path dir, String caller, String dimensions, String secondStatus) throws Exception {
        var writes = rows(dir, "paths.contexts").stream()
                .filter(r -> method(r).equals("lateRead") && r[11].contains(" " + caller + "(")).toList();
        check(writes.size() == 2, "Missing accesses from " + caller);
        // At dst[0] only a genuine import should keep p.n live before its first read.
        check(writes.get(0)[9].equals(dimensions), "Unexpected entry path from " + caller);
        check(writes.get(1)[6].equals(secondStatus), "Incorrect p.n from " + caller);
    }

    public static void main(String[] args) throws Exception {
        var a = new PathCell(1);
        var shared = new PathCell[]{a, a};
        var distinct = new PathCell[]{a, new PathCell(2)};
        PathCases.unknown(shared);
        PathCases.merged(true, a, distinct[1]);
        PathCases.older(3);
        witness("alias", () -> PathCases.alias(shared));
        witness("across", () -> PathCases.across(shared));
        witness("updateAlias", () -> PathCases.updateAlias(shared));
        witness("replaced", () -> PathCases.replaced(distinct));
        witness("reassignCaller", () -> PathCases.reassignCaller(distinct));
        witness("copy", () -> PathCases.copy(shared));
        witness("unobserved", () -> PathCases.unobserved(shared));
        PathCases.observed(new PathCell[]{new PathCell(0)});
        checkImport(Path.of(args[0]), "unobserved", "1", "UNKNOWN");
        checkImport(Path.of(args[0]), "observed", "2", "SAFE");

        Map<String, String> writes = new HashMap<>();
        int stress = 0;
        for (String[] r : rows(Path.of(args[0]), "paths")) {
            check(r[10].equals("-"), "Unexpected truncation or fallback in " + method(r));
            if (method(r).equals("stress")) {
                check(r[6].equals("SAFE") && Integer.parseInt(r[9]) <= 5, "Path lifetime " + r[1]);
                stress++;
            } else if (r[3].equals("write")) {
                writes.merge(method(r), r[6], (x, y) -> x + "," + y);
            } else {
                check(r[6].equals("SAFE"), "Guarded array read in " + method(r));
            }
        }
        check(stress == 128, "Missing stress accesses");
        expect(writes, "SAFE", "unknown", "merged", "older");
        expect(writes, "UNKNOWN", "alias", "replaced", "updateAlias", "reassignCaller");
        expect(writes, "SAFE,UNKNOWN", "across", "opaque", "copy", "lateRead");
        System.out.println("PASS: access paths, conditional imports, 7 JVM witnesses, 64 disjoint lifetimes");
    }
}
