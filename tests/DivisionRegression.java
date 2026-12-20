import java.nio.file.Path;
import java.util.HashMap;

/** Verify the numerical stage independently of symbolic execution. */
public class DivisionRegression extends Regression {
    public static void main(String[] args) throws Exception {
        var results = new HashMap<String, String>();
        for (var row : rows(Path.of(args[0]), "division")) {
            results.merge(method(row), row[6], (a, b) -> a + "," + b);
            check(row[10].equals("-"), "Unexpected resource cap in " + method(row));
        }
        expect(results, "SAFE,SAFE", "viaLength");
        expect(results, "SAFE", "delayed", "positive", "negative", "bothSigns",
                "negativeDivisor", "negativeQuotient", "inPlace", "minDivisor");
        expect(results, "UNREACHABLE", "zeroDivisor");
        expect(results, "UNKNOWN", "zeroQuotient", "overwrite", "overwriteDividend", "merged", "wrap");

        int[] a = new int[1];
        witness("zeroQuotient", () -> DivisionCases.zeroQuotient(new int[0]));
        witness("overwrite", () -> DivisionCases.overwrite(a, -1));
        witness("overwriteDividend", () -> DivisionCases.overwriteDividend(a, 3));
        witness("merged", () -> DivisionCases.merged(a, -1, false));
        witness("wrap", () -> DivisionCases.wrap(a, Integer.MIN_VALUE));
        System.out.println("PASS signed division, quotient lifetime, array lengths and 5 JVM witnesses");
    }
}
