import java.nio.file.Path;
import java.util.*;

/** Null branch filtering, array clone length and JVM replay of shallow copies. */
public class NullRegression extends Regression {
    static void verify(Path dir, int k, boolean smt) throws Exception {
        String name = smt ? "smt-null" : "null-k" + k;
        var lines = rows(dir, name);
        check(lines.size() == 40, "Missing access in " + name);
        Map<String, String> statuses = new HashMap<>();
        for (var r : lines) {
            if (!smt) check(r[10].equals("-"), "Unexpected fallback " + Arrays.toString(r));
            if (r[6].equals("SAFE") && !r[10].equals("smt-unsat"))
                check(Long.parseLong(r[7]) >= 0 && Long.parseLong(r[8]) < 0, Arrays.toString(r));
            statuses.merge(method(r), r[6], (a, b) -> a + "," + b);
        }
        String bug = smt ? "UNSAFE" : "UNKNOWN";
        expect(statuses, "SAFE,UNREACHABLE", "direct");
        expect(statuses, "SAFE", "nested", "erased", "repeated");
        expect(statuses, "SAFE,SAFE", "withHeap");
        expect(statuses, "UNREACHABLE,SAFE", "returned", "forced");
        expect(statuses, "UNREACHABLE", "afterRead", "fromCatch");
        expect(statuses, "UNREACHABLE," + bug, "compare");
        expect(statuses, bug + ",SAFE", "nullable");
        expect(statuses, "UNKNOWN,UNREACHABLE,UNREACHABLE,SAFE", "priorities");
        expect(statuses, bug, "onePast", "custom", "overwritten", "loop", "loopCall");
        expect(statuses, "SAFE,SAFE,SAFE," + bug, "shallow");
        expect(statuses, "SAFE,SAFE," + bug, "sparse");
        expect(statuses, smt ? "SAFE,SAFE,SAFE,SAFE,UNSAFE" : "SAFE,SAFE,UNKNOWN,SAFE,UNKNOWN", "snapshot");
        if (k > 0) expect(statuses, "UNREACHABLE,UNREACHABLE", "fields");
        else check(statuses.get("fields").endsWith(",UNREACHABLE"), "Lost clone after field store");
        if (!smt) return;
        var replay = rows(dir, name + ".witnesses");
        check(replay.size() == 10, "Expected ten clone/null witnesses");
        for (var w : replay) {
            check(w[10].equals("VERIFIED"), Arrays.toString(w));
            if (method(w).equals("sparse"))
                check(w[6].contains("\"200\":7"), "Missing original element " + w[6]);
        }
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        for (int k = 0; k <= 3; k++) verify(dir, k, false);
        verify(dir, 3, true);
        System.out.println("PASS: 40 null and array clone accesses at K=0..3, 10 replayed witnesses");
    }
}
