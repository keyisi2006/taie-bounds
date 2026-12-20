import java.nio.file.Path;
import java.util.*;

/** Return projections must improve precision without preserving stale fields. */
public class ReturnRegression extends Regression {
    private static ReturnBox[] data(int value) {
        ReturnBox box = new ReturnBox(0, new int[1]);
        box.value = value;
        return new ReturnBox[]{box};
    }

    private static void concrete() {
        ReturnCases.copy(data(0), 0);
        ReturnCases.scalar(data(0));
        ReturnCases.nonfinal(data(0));
        ReturnCases.wrapped(data(0));
        ReturnCases.recursive(data(0), 5);
        ReturnCases.viaCast(data(0));
        ReturnCases.viaHandler(data(0));
        ReturnCases.nullable(data(0), true, 0);
        ReturnCases.nullable(data(0), false, 0);
        witness("rebind", () -> ReturnCases.rebind(data(0)));
        witness("resultRebind", () -> ReturnCases.resultRebind(data(0)));
        witness("aliases", () -> ReturnCases.aliases(data(1)));
        witness("overwritten", () -> ReturnCases.overwritten(data(1)));
        witness("exceptional", () -> ReturnCases.exceptional(data(0)));
    }

    private static void verify(Path dir, int k) throws Exception {
        var lines = rows(dir, "returns-k" + k);
        check(lines.size() == 26, "Missing return access at K=" + k);
        var writes = new HashMap<String, String>();
        for (var row : lines) {
            String m = method(row);
            String detail = "K=" + k + " " + Arrays.toString(row);
            check(row[10].equals("-"), "Unexpected fallback " + detail);
            if (row[3].equals("read")) check(row[6].equals("SAFE"), detail);
            else check(writes.put(m, row[6]) == null, detail);
            if (row[6].equals("SAFE"))
                check(Long.parseLong(row[7]) >= 0 && Long.parseLong(row[8]) < 0, detail);
        }
        expect(writes, "SAFE", "copy", "scalar", "nonfinal", "wrapped", "recursive", "viaCast", "viaHandler");
        expect(writes, "UNKNOWN", "rebind", "resultRebind", "aliases", "overwritten", "exceptional");
        // The nullable join may lose the conditional length equality.
        check(Set.of("UNKNOWN", "SAFE").contains(writes.get("nullable")), "nullable at K=" + k);
    }

    public static void main(String[] args) throws Exception {
        concrete();
        for (int k = 0; k <= 3; k++) verify(Path.of(args[0]), k);
        System.out.println("PASS: 26 return-path accesses at K=0..3, 5 JVM witnesses");
    }
}
