import java.nio.file.Path;
import java.util.*;

/** Include actual counterexamples for all sites that must stay unproved. */
public class BindingRegression extends Regression {
    private static void concrete() {
        BindingCases.small();
        BindingCases.large();
        BindingCases.first();
        BindingCases.last();
        BindingCases.publishSmall();
        BindingCases.publishLarge();
        BindingBox[] cells = {new BindingBox(), new BindingBox()};
        BindingCases.fromResult(cells, false);
        BindingCases.mixed(true);
        BindingCases.aliases(false);
        BindingCases.right();
        BindingCases.nullable(true);
        for (int n : new int[]{0, 1, 3, 1000}) BindingCases.scaled(cells, n);
        witness("fromResult", () -> BindingCases.fromResult(cells, true));
        witness("writeSecond", () -> BindingCases.mixed(false));
        witness("interfere", () -> BindingCases.aliases(true));
        witness("generation", BindingCases::generation);
        witness("reassigned", BindingCases::reassigned);
        witness("overwritten", BindingCases::overwritten);
        witness("left", BindingCases::left);
        witness("nullable", () -> BindingCases.nullable(false));
    }

    private static void verify(Path dir, int k) throws Exception {
        String name = "bindings-k" + k;
        var lines = rows(dir, name);
        check(lines.size() == 18, name + " access count");
        var statuses = new HashMap<String, String>();
        for (var r : lines) {
            String m = method(r);
            statuses.merge(m, r[6], (a, b) -> a + "," + b);
            check(r[10].equals("-"), name + " budget " + Arrays.toString(r));
            if (r[6].equals("SAFE"))
                check(Long.parseLong(r[7]) >= 0 && Long.parseLong(r[8]) < 0, Arrays.toString(r));
            if ((m.equals("write") && k == 0) || (m.equals("use") && k == 1))
                check(Integer.parseInt(r[9]) <= 4 && r[8].equals("-1"), "Lost group " + name + " " + m);
        }
        expect(statuses, "SAFE", "write", "use", "publishSmall", "publishLarge", "pair", "scaled");
        expect(statuses, "SAFE,SAFE", "choose");
        expect(statuses, "SAFE,UNKNOWN", "fromResult", "left");
        expect(statuses, "UNKNOWN", "interfere", "writeSecond", "generation", "reassigned",
                "overwritten", "nullable");
    }

    public static void main(String[] args) throws Exception {
        concrete();
        for (int k = 0; k <= 3; k++) verify(Path.of(args[0]), k);
        System.out.println("PASS: 18 field-binding accesses at K=0..3, 8 JVM witnesses");
    }
}
