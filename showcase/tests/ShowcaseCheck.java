import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Compare the same bytecode sites, including distinct accesses on one line. */
public class ShowcaseCheck {
    private static final List<String> CONFIGS = List.of(
            "interval", "octagon", "no-stride", "intra", "no-fields", "k0", "k1", "full", "smt");
    private static final List<String> PROGRAMS = List.of("StereoMixer", "EventJournal", "TileCodec");
    private static final List<String> STATUSES = List.of(
            "SAFE", "UNSAFE", "UNKNOWN", "UNREACHABLE", "NOT_COVERED");

    private record Site(String signature, String line, String stmt, String access) {
        static Site parse(String[] r) { return new Site(r[0], r[1], r[2], r[3]); }

        String program() { return signature.substring(1, signature.indexOf(':')).split("[$]")[0]; }

        String method() {
            int paren = signature.indexOf('(');
            return signature.substring(signature.lastIndexOf(' ', paren) + 1, paren);
        }
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static List<String[]> rows(Path dir, String name) throws Exception {
        return Files.readAllLines(dir.resolve(name + ".tsv")).stream().skip(1)
                .map(line -> line.split("\t", -1)).toList();
    }

    private static Map<Site, String> report(Path dir, String config) throws Exception {
        var results = new LinkedHashMap<Site, String>();
        for (String[] row : rows(dir, config)) {
            Site site = Site.parse(row);
            String detail = config + " " + site + " " + row[10];
            check(results.put(site, row[6]) == null, "Duplicate " + detail);
            check(STATUSES.contains(row[6]), detail);
            check(row[10].equals("-") || row[10].startsWith("smt-")
                    || config.equals("session") && row[10].equals("no-context"), "Fallback " + detail);
            if (!config.equals("session")) check(!row[6].equals("NOT_COVERED"), detail);
        }
        return results;
    }

    private static void summarize(List<String> table, String config, Map<Site, String> report) {
        var line = new StringJoiner("\t").add(config);
        for (String program : PROGRAMS) {
            long safe = report.entrySet().stream().filter(e -> e.getKey().program().equals(program)
                    && e.getValue().equals("SAFE")).count();
            line.add(Long.toString(safe));
        }
        for (String status : STATUSES)
            line.add(Integer.toString(Collections.frequency(report.values(), status)));
        table.add(line.toString());
    }

    private static void verifyWitnesses(Path dir, Map<Site, String> full, Map<Site, String> smt) throws Exception {
        Set<String> bugs = new HashSet<>(Set.of("legacyPeak", "seal", "legacyRight", "legacyLast"));
        for (var row : rows(dir, "smt.witnesses")) {
            var site = Site.parse(row);
            check(bugs.remove(site.method()), "Unexpected witness " + site);
            check("UNKNOWN".equals(full.get(site)) && "UNSAFE".equals(smt.get(site)), "Wrong verdict " + site);
            check(row[10].equals("VERIFIED"), "Replay failed " + site + " " + row[10]);
            if (site.method().equals("seal")) check(row[5].contains(" legacyEncode("), "Wrong encoder");
        }
        check(bugs.isEmpty() && Collections.frequency(smt.values(), "UNSAFE") == 4, "Missing bugs " + bugs);
        var contexts = rows(dir, "smt.contexts");
        check(contexts.stream().anyMatch(r -> Site.parse(r).method().equals("seal")
                && r[11].contains(" command(") && r[6].equals("SAFE") && r[8].equals("-1")),
                "Lost safe trailer in command()");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        List<String> totals = new ArrayList<>();
        totals.add("config\t" + String.join("\t", PROGRAMS) + "\t" + String.join("\t", STATUSES));
        var reports = new LinkedHashMap<String, Map<Site, String>>();
        for (String config : CONFIGS) {
            var report = report(dir, config);
            reports.put(config, report);
            summarize(totals, config, report);
        }

        var full = reports.get("full");
        var smt = reports.get("smt");
        check(full.size() == 79, "Unexpected library access count " + full.size());
        var comparison = new ArrayList<String>();
        comparison.add("method\tline\tstmt\taccess\t" + String.join("\t", CONFIGS));
        reports.forEach((name, results) -> check(results.keySet().equals(full.keySet()), "Different sites " + name));
        for (Site s : full.keySet()) {
            if (Set.of("preview", "split", "peaks", "writeFrame", "readRecords", "mask", "sameTrailer",
                    "pack", "unpack").contains(s.method()))
                check(full.get(s).equals("SAFE"), "Lost abstract proof " + s);
            if (s.method().equals("sample") || s.method().equals("brushPreview"))
                check(smt.get(s).equals("SAFE"), "Lost pixel proof " + s);
            var line = new StringJoiner("\t").add(s.signature()).add(s.line()).add(s.stmt()).add(s.access());
            reports.values().forEach(r -> line.add(r.get(s)));
            comparison.add(line.toString());
        }
        var peaks = rows(dir, "full").stream()
                .filter(r -> Site.parse(r).method().equals("peaks") && r[3].equals("read"))
                .map(r -> r[7] + "," + r[8]).sorted().toList();
        check(peaks.equals(List.of("0,-2", "1,-1")), "Lost pcm bounds in peaks " + peaks);
        verifyWitnesses(dir, full, smt);
        Files.write(dir.resolve("comparison.tsv"), comparison);
        Files.write(dir.resolve("summary.tsv"), totals);
        totals.forEach(System.out::println);

        var session = report(dir, "session");
        check(session.size() == 89, "Unexpected session access count " + session.size());
        for (String name : List.of("LoopStation", "StereoMixer", "EventJournal", "TileCodec"))
            check(session.entrySet().stream().anyMatch(e -> e.getKey().program().equals(name)
                    && !e.getValue().equals("NOT_COVERED")), "Missing module " + name);
        session.forEach((s, status) -> {
            if (s.method().startsWith("legacy")) check(status.equals("NOT_COVERED"), "Unexpected call " + s);
        });
        System.out.println("LoopStation.export: " + Collections.frequency(session.values(), "SAFE") + " SAFE, "
                + Collections.frequency(session.values(), "UNKNOWN") + " UNKNOWN, "
                + Collections.frequency(session.values(), "NOT_COVERED") + " NOT_COVERED");
        System.out.println("PASS: 79 library accesses, 4 verified witnesses, 1 cross-module export");
    }
}
