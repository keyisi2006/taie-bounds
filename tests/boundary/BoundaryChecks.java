package bounds;

import java.nio.file.*;
import java.util.*;

/** Check conservative results before and after SMT refinement. */
public class BoundaryChecks {
    private static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static void results(Path dir, String run) throws Exception {
        var remaining = new HashSet<>(List.of("OpenBase", "CopyBox", "initInterface", "Early",
                "handlerInCaller", "cloneFailure", "objectFailure", "inherited", "initMissing",
                "catchMissing", "lambda"));
        var lines = Files.readAllLines(dir.resolve(run + ".tsv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] row = line.split("\t");
            String sig = row[0];
            String name = sig.substring(sig.lastIndexOf(' ', sig.indexOf('(')) + 1, sig.indexOf('('));
            if (name.equals("$values")) continue;
            if (name.equals("<init>")) name = sig.substring(1, sig.indexOf(':'));
            check(remaining.remove(name) && row[6].equals("UNKNOWN"), line);
            check(!row[10].contains("budget") && !row[10].contains("mismatch"), line);
            if (run.equals("refined")) {
                String reason = switch (name) {
                    case "OpenBase", "CopyBox" -> "object-input";
                    case "initInterface" -> "interface-initializer";
                    case "handlerInCaller", "cloneFailure", "objectFailure" -> "oom-handler";
                    case "lambda" -> "dynamic-call";
                    default -> null;
                };
                if (reason != null) check(row[10].equals("smt-" + reason), line);
            }
        }
        check(remaining.isEmpty(), "Missing cases " + remaining);
        check(Files.readAllLines(dir.resolve(run + ".witnesses.tsv")).size() == 1, "Spurious witness");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        results(dir, "abstract");
        results(dir, "refined");
        System.out.println("PASS: constructor inputs, initialization, missing types, lambda and OOM");
    }
}
