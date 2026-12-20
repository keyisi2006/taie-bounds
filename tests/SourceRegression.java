package bounds;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

import static bounds.ReportModel.*;

/** Exercise the real javac line table and Tai-e statements in both report formats. */
public class SourceRegression {
    private static void check(boolean condition, Object message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String expression(ReportModel report, Finding f) {
        Span span = f.span();
        if (span.start() < 0) return "-";
        var lines = report.sources.byDisplayPath(f.sourceFile()).lines();
        var text = new StringJoiner("\n");
        for (int n = span.line(); n <= span.endLine(); n++) {
            String line = lines.get(n - 1);
            text.add(line.substring(n == span.line() ? span.start() : 0,
                    n == span.endLine() ? span.end() : line.length()));
        }
        return text.toString().replaceAll("\\s+", "");
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        var suite = Map.of("SourceCases", dir.resolve("source-map.tsv"));
        var report = ReportModel.load("Source", suite, List.of(Path.of("examples")));
        var groups = new TreeMap<String, List<Finding>>();
        for (var f : report.findings) {
            String name = f.method().methodName().equals("over") ? f.method().display() : f.method().methodName();
            groups.computeIfAbsent(name, k -> new ArrayList<>()).add(f);
        }
        Map<String, String> actual = new TreeMap<>();
        groups.forEach((key, rows) -> {
            rows.sort(Comparator.comparingInt(Finding::stmt));
            var parts = new StringJoiner(" ");
            for (var f : rows) parts.add(f.accessKind().charAt(0) + expression(report, f));
            actual.put(key, parts.toString());
        });
        var expected = Map.ofEntries(
                Map.entry("chain", "wdata[j] wdata[i]"),
                Map.entry("split", "ra[i] rb[i] ra[i+1] wdata[i]"),
                Map.entry("grouped", "rdata[i] rdata[j] rdata[i] wdata[j] rdata[i] rdata[i]"),
                Map.entry("compound", "ra[i] rdata[i] wa[i] rdata[i] wdata[i] ra[i] wa[i]"),
                Map.entry("nested", "ra[i] rm[a[i]] ra[i+1] ra[i] ra[a[i]] wm[a[i]][a[i+1]]"),
                Map.entry("loop", "wa[i] ra[i++] wa[i++]"),
                Map.entry("controls", "ra[i] ra[i] ra[i] wa[i] ra[i]"),
                Map.entry("locks", "rlocks[i]"),
                // javac also reads each element of the row using a synthetic index.
                Map.entry("enhanced", "rm[i] r-"),
                Map.entry("multiline", "ra[i+1]"),
                Map.entry("noise", "rdata[i] wa[i]"),
                Map.entry("arguments", "ra[0] ra[1]"),
                Map.entry("SourceCases.over(int[])", "ra[0]"),
                Map.entry("SourceCases.over(long[])", "rb[1]"),
                Map.entry("SourceCases$Nested.over(int[])", "ra[2]"),
                Map.entry("generated", "w- w-"));
        check(expected.equals(actual), actual);
        var split = groups.get("split").get(3);
        check(split.line() + 1 == split.irLine(), "Missing cross-line correction " + split);
        var grouped = groups.get("grouped");
        check(grouped.get(4).span().start() < grouped.get(5).span().start(), "Duplicate read columns");
        var compound = groups.get("compound");
        check(compound.get(0).span().equals(compound.get(2).span()), "Compound read/write split");
        var multiline = groups.get("multiline").get(0);
        check(multiline.span().endLine() == multiline.line() + 1, "Multiline index");

        Path html = dir.resolve("source-map.html");
        HtmlReport.write(report, html);
        String page = Files.readString(html);
        String tag = "<script id=\"report-data\" type=\"application/json\">";
        int start = page.indexOf(tag) + tag.length();
        var data = new ObjectMapper().readTree(page.substring(start, page.indexOf("</script>", start)));
        var row = data.get("findings").get(report.findings.indexOf(split));
        check(row.get("line").asInt() == split.line() && row.get("irLine").asInt() == split.irLine()
                && row.get("sourceLine").asText().substring(row.get("spanStart").asInt(),
                row.get("spanEnd").asInt()).equals("data[i]"), row);
        var output = new ByteArrayOutputStream();
        new TerminalReport(new PrintStream(output, true, StandardCharsets.UTF_8), false, true).render(report, null);
        String terminal = output.toString(StandardCharsets.UTF_8);
        check(terminal.contains("SourceCases.java:" + split.line() + " (stmt #" + split.stmt()
                + ", IR L" + split.irLine() + ")"), "Terminal location");
        check(ReportModel.load("Missing", suite, List.of()).findings.stream()
                .allMatch(f -> f.span().start() < 0 && f.line() == f.irLine()), "Missing source");
        Path broken = Files.createDirectories(dir.resolve("invalid"));
        Files.writeString(broken.resolve("SourceCases.java"), "class SourceCases { void broken(");
        check(ReportModel.load("Broken", suite, List.of(broken)).findings.stream()
                .allMatch(f -> f.span().start() < 0 && f.line() == f.irLine()), "Invalid source");
        System.out.println("PASS: Java AST source locations for HTML, terminal and line-only fallback");
    }
}
