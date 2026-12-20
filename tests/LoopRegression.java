import java.nio.file.Path;
import java.util.*;

/** Check both bounds after a nested loop and retain real counterexamples. */
public class LoopRegression extends Regression {
    private static void verify(Path dir, String name) throws Exception {
        var status = new HashMap<String, String>();
        for (var row : rows(dir, name)) {
            String detail = name + " " + Arrays.toString(row);
            check(row[10].equals("-"), "Unexpected fallback " + detail);
            status.merge(method(row), row[6], (a, b) -> a + "," + b);
            if (row[6].equals("SAFE"))
                check(row[7].equals("0") && row[8].equals("-1"), detail);
        }
        expect(status, "SAFE,SAFE", "encode", "expand");
        expect(status, "SAFE", "skip", "recovery");
        expect(status, "UNKNOWN", "tooShort", "drift");
    }

    public static void main(String[] args) throws Exception {
        int[] result = LoopCases.encode(LoopCases.expand(new int[]{1, 2, 3, 4}));
        check(Arrays.equals(result, new int[]{8, 16, 24, 32}), "Nested loops");
        int[] data = new int[10000];
        LoopCases.recovery(data, 0);
        LoopCases.skip(data, true);
        check(data[9998] == -1 && data[9999] == 9999, "Handler and continue");
        witness("tooShort", LoopCases::tooShort);
        witness("drift", LoopCases::drift);
        for (String mode : List.of("full", "octagon", "intra"))
            verify(Path.of(args[0]), "loops-" + mode);
        System.out.println("PASS: nested loops, multiple back edges, catch loops and 2 JVM witnesses");
    }
}
