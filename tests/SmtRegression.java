import java.nio.file.Path;
import java.util.*;

/** End-to-end checks for Stage 3 symbolic execution, completeness and JVM replay. */
public class SmtRegression extends Regression {
    private static Path dir;

    private static Map<String, String> byMethod(String name, int expectedRows) throws Exception {
        var rows = rows(dir, name);
        check(rows.size() == expectedRows, name + " row count " + rows.size() + " != " + expectedRows);
        var map = new LinkedHashMap<String, String>();
        for (var r : rows) {
            map.merge(method(r), r[6], (a, b) -> a + "," + b);
        }
        return map;
    }

    private static Map<String, String> notesByMethod(String name) throws Exception {
        var map = new LinkedHashMap<String, String>();
        for (var r : rows(dir, name)) {
            map.merge(method(r), r[10], (a, b) -> a + "," + b);
        }
        return map;
    }

    private static void verifySmtCases(String name) throws Exception {
        var status = byMethod(name, 32);
        var notes = notesByMethod(name);
        expect(status, "SAFE", "allocation", "divisor", "bounded");
        expect(status, "SAFE,SAFE,SAFE", "zeroes");
        expect(status, "SAFE,SAFE,UNSAFE", "alias");
        expect(status, "SAFE,SAFE,SAFE,SAFE,UNSAFE", "original");
        expect(status, "SAFE,SAFE,UNSAFE", "sparse");
        expect(status, "UNSAFE,SAFE", "earlier");
        expect(status, "SAFE,SAFE,UNSAFE", "byteArray");
        expect(status, "UNSAFE", "signed", "minDiv", "shift", "narrow", "caught",
                "loop", "descend", "longBounds");
        expect(status, "UNKNOWN", "nullBase", "unsupported");

        check(notes.get("divisor").equals("smt-unsat"), "divisor note: " + notes.get("divisor"));
        check(notes.get("bounded").equals("smt-unsat"), "bounded note: " + notes.get("bounded"));
        check(notes.get("zeroes").equals("smt-unsat,smt-unsat,smt-unsat"), "zeroes notes: " + notes.get("zeroes"));
        check(notes.get("earlier").equals("smt-sat,smt-unsat"), "earlier notes: " + notes.get("earlier"));
        check(notes.get("nullBase").equals("smt-no-path"), "nullBase note: " + notes.get("nullBase"));
        check(notes.get("unsupported").equals("smt-opaque-call"), "unsupported note: " + notes.get("unsupported"));

        var witnesses = rows(dir, name + ".witnesses");
        check(witnesses.size() == 13, name + " witness count " + witnesses.size());
        Map<String, String[]> byWitness = new HashMap<>();
        for (var w : witnesses) {
            check(w[10].equals("VERIFIED"), name + " unverified witness: " + Arrays.toString(w));
            byWitness.put(method(w), w);
        }
        check(byWitness.get("signed")[6].contains("[-7]"), "signed input: " + byWitness.get("signed")[6]);
        check(byWitness.get("minDiv")[6].contains("-2147483648,-1"), "minDiv input: " + byWitness.get("minDiv")[6]);
        check(byWitness.get("original")[6].equals("{\"args\":[[5]]}"),
                "original input must capture initial element: " + byWitness.get("original")[6]);
        check(byWitness.get("sparse")[6].contains("\"length\":1000000")
                && byWitness.get("sparse")[6].contains("\"999999\":-77"),
                "sparse input: " + byWitness.get("sparse")[6]);
        check(byWitness.get("alias")[6].contains("\"alias\":\"args[0]\""),
                "alias input: " + byWitness.get("alias")[6]);
        check(byWitness.get("descend")[5].equals("<SmtCases: void recursion()>")
                && byWitness.get("descend")[9].split(" -> ").length == 6,
                "descend stack: " + byWitness.get("descend")[9]);
    }

    private static void verifyLimits() throws Exception {
        var tight = byMethod("smt-cases-tight", 32);
        var tightNotes = notesByMethod("smt-cases-tight");
        expect(tight, "UNKNOWN", "bounded", "loop", "descend");
        check(tightNotes.get("bounded").equals("smt-loop-limit"), "bounded limit: " + tightNotes.get("bounded"));
        check(tightNotes.get("loop").equals("smt-loop-limit"), "loop limit: " + tightNotes.get("loop"));
        check(tightNotes.get("descend").equals("smt-depth-limit"), "descend limit: " + tightNotes.get("descend"));

        // Which queries exceed the short deadline depends on the machine.
        var timed = rows(dir, "smt-timeouts");
        check(timed.size() == 26, "Missing timeout targets");
        for (var r : timed)
            check(!r[10].contains("smt-interrupted"), "Previous timeout cancelled " + method(r));

        var steps = byMethod("smt-cases-steps", 32);
        var stepNotes = notesByMethod("smt-cases-steps");
        expect(steps, "UNKNOWN", "bounded", "loop", "descend");
        for (String m : List.of("bounded", "loop", "descend")) {
            check(stepNotes.get(m).equals("smt-step-limit"), m + " step limit: " + stepNotes.get(m));
        }
    }

    private static void verifyDesign() throws Exception {
        var rows = rows(dir, "smt-design");
        check(rows.size() == 47, "smt-design count " + rows.size());
        long safe = rows.stream().filter(r -> r[6].equals("SAFE")).count();
        long unsafe = rows.stream().filter(r -> r[6].equals("UNSAFE")).count();
        long unknown = rows.stream().filter(r -> r[6].equals("UNKNOWN")).count();
        long unreachable = rows.stream().filter(r -> r[6].equals("UNREACHABLE")).count();
        check(safe == 27 && unsafe == 19 && unknown == 0 && unreachable == 1,
                "smt-design summary: " + safe + "/" + unsafe + "/" + unknown + "/" + unreachable);

        var notes = notesByMethod("smt-design");
        for (String m : List.of("threeVars", "sum", "parity")) {
            check(notes.get(m).equals("smt-unsat"), m + " expected smt-unsat, got " + notes.get(m));
        }
        var witnesses = rows(dir, "smt-design.witnesses");
        check(witnesses.size() == 19, "smt-design witness count " + witnesses.size());
        int verified = 0, skipped = 0;
        for (var w : witnesses) {
            if (method(w).equals("wrap")) {
                check(w[10].equals("SKIPPED:large-array"), "wrap verification: " + w[10]);
                skipped++;
            } else {
                check(w[10].equals("VERIFIED"), "design unverified witness: " + Arrays.toString(w));
                verified++;
            }
        }
        check(verified == 18 && skipped == 1, "smt-design replay tally " + verified + "/" + skipped);
    }

    private static void verifyComplementarity() throws Exception {
        var status = byMethod("smt-interval", 26);
        var notes = notesByMethod("smt-interval");
        for (String bug : BUGS) expect(status, "UNSAFE", bug);
        for (String acyclic : List.of("chain", "guarded", "nonEmpty", "parity", "sum", "threeVars")) {
            expect(status, "SAFE", acyclic);
            check(notes.get(acyclic).equals("smt-unsat"), acyclic + " note: " + notes.get(acyclic));
        }
        for (String looped : List.of("linear", "reverse", "post", "fixed", "branch", "reset",
                "odd", "twoHops", "coprime")) {
            expect(status, "UNKNOWN", looped);
            check(notes.get(looped).equals("smt-loop-limit") || notes.get(looped).equals("smt-timeout"),
                    looped + " expected loop-limit/timeout, got " + notes.get(looped));
        }
        expect(status, "UNKNOWN,UNKNOWN", "copy");
    }

    private static void verifyInter() throws Exception {
        var rows = rows(dir, "smt-inter");
        check(rows.size() == 35, "smt-inter count " + rows.size());
        long safe = rows.stream().filter(r -> r[6].equals("SAFE")).count();
        long unsafe = rows.stream().filter(r -> r[6].equals("UNSAFE")).count();
        long unknown = rows.stream().filter(r -> r[6].equals("UNKNOWN")).count();
        long unreachable = rows.stream().filter(r -> r[6].equals("UNREACHABLE")).count();
        check(safe == 18 && unsafe == 11 && unknown == 2 && unreachable == 4,
                "smt-inter summary: " + safe + "/" + unsafe + "/" + unknown + "/" + unreachable);

        var witnesses = rows(dir, "smt-inter.witnesses");
        check(witnesses.size() == 12, "smt-inter witness count " + witnesses.size());
        for (var w : witnesses) {
            check(w[10].equals("VERIFIED"), "inter unverified witness: " + Arrays.toString(w));
        }
        var readContexts = rows(dir, "smt-inter.contexts").stream()
                .filter(r -> method(r).equals("read")).map(r -> r[6]).sorted().toList();
        check(readContexts.equals(List.of("SAFE", "UNSAFE")), "read contexts: " + readContexts);

        var k0 = byMethod("smt-inter-k0", 35);
        var k0Notes = notesByMethod("smt-inter-k0");
        expect(k0, "SAFE,SAFE", "depth");
        expect(k0, "SAFE", "increment");
        expect(k0, "UNKNOWN", "loop");
        check(k0Notes.get("increment").equals("smt-unsat"), "k0 increment note: " + k0Notes.get("increment"));
        check(k0Notes.get("loop").equals("smt-loop-limit"), "k0 loop note: " + k0Notes.get("loop"));
    }

    private static void verifyFieldsAndPointers() throws Exception {
        var fields = rows(dir, "smt-fields");
        check(fields.size() == 25, "smt-fields count " + fields.size());
        check(fields.stream().filter(r -> r[6].equals("SAFE")).count() == 11
                && fields.stream().filter(r -> r[6].equals("UNSAFE")).count() == 13
                && fields.stream().filter(r -> r[6].equals("UNKNOWN")).count() == 1,
                "smt-fields summary mismatch");
        var fieldWitnesses = rows(dir, "smt-fields.witnesses");
        check(fieldWitnesses.size() == 13, "smt-fields witness count " + fieldWitnesses.size());
        for (var w : fieldWitnesses) {
            check(w[10].equals("VERIFIED"), "field unverified witness: " + Arrays.toString(w));
        }

        var pointers = rows(dir, "smt-pointers");
        check(pointers.size() == 17, "smt-pointers count " + pointers.size());
        check(pointers.stream().filter(r -> r[6].equals("SAFE")).count() == 8
                && pointers.stream().filter(r -> r[6].equals("UNSAFE")).count() == 9
                && pointers.stream().filter(r -> r[6].equals("UNKNOWN")).count() == 0,
                "smt-pointers summary mismatch");
        var pointerWitnesses = rows(dir, "smt-pointers.witnesses");
        check(pointerWitnesses.size() == 11, "smt-pointers witness count " + pointerWitnesses.size());
        for (var w : pointerWitnesses) {
            check(w[10].equals("VERIFIED"), "pointer unverified witness: " + Arrays.toString(w));
        }

        var openPush = rows(dir, "smt-pointers-open.contexts");
        check(openPush.size() == 1 && openPush.get(0)[6].equals("UNKNOWN")
                && openPush.get(0)[10].equals("smt-object-input"),
                "open A.push should remain UNKNOWN: " + Arrays.toString(openPush.get(0)));
        check(rows(dir, "smt-pointers-open.witnesses").isEmpty(), "open A.push should have no witness");
    }

    public static void main(String[] args) throws Exception {
        dir = Path.of(args[0]);
        verifySmtCases("smt-cases");
        verifySmtCases("smt-cases-autoload");
        verifyLimits();
        verifyDesign();
        verifyComplementarity();
        verifyInter();
        verifyFieldsAndPointers();
        System.out.println("PASS: Stage 3 SMT refinement, 67/68 JVM-replayed witnesses, limits, autoload, complementarity");
    }
}
