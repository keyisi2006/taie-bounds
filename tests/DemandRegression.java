import java.nio.file.Path;
import java.util.*;

/** Precision and dimension checks for demand propagation without SMT. */
public class DemandRegression extends Regression {
    private static void verify(Path dir, int k) throws Exception {
        var lines = rows(dir, "demand-k" + k);
        check(lines.size() == 4, "Missing demand access at K=" + k);
        var status = new HashMap<String, String>();
        for (var row : lines) {
            String method = method(row);
            status.put(method, row[6]);
            check(row[10].equals("-"), "Unexpected fallback " + Arrays.toString(row));
            if (method.equals("left") && k == 0)
                check(Integer.parseInt(row[9]) <= 2, "Unrelated box reached left: " + Arrays.toString(row));
            if (method.equals("read"))
                check(row[7].equals("0") && row[8].equals("-1"), "Lost p.i: " + Arrays.toString(row));
        }
        expect(status, "SAFE", "left", "read");
        expect(status, "UNKNOWN", "swap", "indirect");
    }

    public static void main(String[] args) throws Exception {
        DemandCases.start();
        witness("recursive", DemandCases::recursive);
        witness("indirect", DemandCases::indirect);
        for (int k = 0; k <= 3; k++) verify(Path.of(args[0]), k);
        System.out.println("PASS: heap demand pruning and merged final fields at K=0..3, 2 JVM witnesses");
    }
}
