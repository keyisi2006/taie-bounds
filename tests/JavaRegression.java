import java.nio.file.Path;
import java.util.*;

/** No SMT assistance. Each UNKNOWN here has a concrete failing input. */
public class JavaRegression extends Regression {
    public static void main(String[] args) throws Exception {
        var dir = Path.of(args[0]);
        var bad = Map.<String, Runnable>of(
                "tooShort", () -> JavaCases.tooShort(JavaCases.Color.BLUE),
                "onePast", JavaCases::onePast,
                "mutableField", JavaCases::mutableField,
                "variableLength", JavaCases::variableLength,
                "twoStores", JavaCases::twoStores,
                "fakeEnum", JavaCases::fakeEnum,
                "fakeExit", () -> JavaCases.fakeExit(new int[0]),
                "reverseBad", () -> JavaCases.reverseBad(new int[1], 0),
                "addWrap", () -> JavaCases.addWrap(new int[1], Integer.MAX_VALUE, 1),
                "subWrap", () -> JavaCases.subWrap(new int[1], Integer.MAX_VALUE, -1));
        bad.forEach(Regression::witness);
        var found = new HashSet<String>();
        int switches = 0;
        for (var r : rows(dir, "java-cases")) {
            String name = method(r);
            found.add(name);
            String expected = bad.containsKey(name) ? "UNKNOWN" : "SAFE";
            check(r[6].equals(expected) && r[10].equals("-"), Arrays.toString(r));
            if (r[0].startsWith("<JavaCases$1:")) switches++;
            if (name.equals("reverse") || name.equals("byOrdinal") || name.equals("select"))
                check(r[7].equals("0") && r[8].equals("-1"), "Lost bound: " + Arrays.toString(r));
        }
        check(switches == 3, "Expected three generated switch table writes");
        check(found.containsAll(bad.keySet()) && found.containsAll(List.of("halt", "afterCall",
                "afterCatch", "last", "byOrdinal", "select", "forward", "inPlace", "reverse")),
                "Missing Java cases: " + found);
        var external = rows(dir, "enum-cli");
        check(external.size() == 1 && external.get(0)[6].equals("SAFE"), "Missing compiler enum metadata");
        System.out.println("PASS: enum tables, fixed arrays, System.exit, addition/subtraction, 10 JVM witnesses");
    }
}
