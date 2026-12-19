import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Stage 2 alone must prove stable paths without hiding real alias bugs. */
public class PathRegression extends Regression {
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
        expect(writes, "SAFE,UNKNOWN", "across", "opaque", "copy");
        System.out.println("PASS: access paths, 6 JVM witnesses, 64 disjoint lifetimes");
    }
}
