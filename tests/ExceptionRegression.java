import java.nio.file.Path;
import java.util.*;

/** Every check here runs with SMT disabled, including caught arithmetic errors. */
public class ExceptionRegression extends Regression {
    private static void concrete() {
        ExceptionCases.beforeAssignment(0);
        ExceptionCases.beforeAssignment(1);
        ExceptionCases.negative(-1);
        ExceptionCases.bounds(0);
        ExceptionCases.bounds(1);
        ExceptionCases.ordered();
        ExceptionCases.split(true);
        ExceptionCases.fresh(false);
        ExceptionCases.fresh(true);
        ExceptionCases.finallyWrite();
        ExceptionCases.safeStore();
        ExceptionCases.typed();
        ExceptionCases.unknown(new ExBox[]{new ExBox(1)});
        ExceptionCases.keepTarget();
        ExceptionCases.retry(5);
        witness("split", () -> ExceptionCases.split(false));
        witness("bad", ExceptionCases::bad);
        witness("viaField", ExceptionCases::viaField);
        witness("generations", ExceptionCases::generations);
        witness("throughRecursion", ExceptionCases::throughRecursion);
    }

    private static void verify(Path dir, int k) throws Exception {
        var lines = rows(dir, "exceptions-k" + k);
        check(lines.size() == 28, "Exception access count K=" + k);
        var statuses = new HashMap<String, String>();
        for (var r : lines) {
            check(r[10].equals("-"), "Unexpected fallback " + Arrays.toString(r));
            if (r[6].equals("SAFE"))
                check(Long.parseLong(r[7]) >= 0 && Long.parseLong(r[8]) < 0, Arrays.toString(r));
            statuses.merge(method(r), r[6], (a, b) -> a + "," + b);
        }
        expect(statuses, "SAFE,SAFE", "beforeAssignment", "unknown");
        expect(statuses, "SAFE", "fresh", "finallyWrite", "retry", "keepTarget");
        expect(statuses, "UNREACHABLE,SAFE", "negative", "typed");
        expect(statuses, "SAFE,UNREACHABLE", "safeStore");
        expect(statuses, "UNKNOWN,UNREACHABLE,SAFE", "bounds");
        expect(statuses, "UNKNOWN", "bad", "throughRecursion");
        expect(statuses, "SAFE,UNKNOWN", "generations", "viaField");
        check(statuses.get("split").startsWith("UNKNOWN,"), "Lost normal-path overflow");
        if (k > 0) {
            expect(statuses, "UNREACHABLE,SAFE,UNREACHABLE", "ordered");
            expect(statuses, "UNKNOWN,SAFE", "split");
        }
    }

    public static void main(String[] args) throws Exception {
        concrete();
        for (int k = 0; k <= 3; k++) verify(Path.of(args[0]), k);
        System.out.println("PASS: 28 exception accesses at K=0..3, 5 JVM witnesses");
    }
}
