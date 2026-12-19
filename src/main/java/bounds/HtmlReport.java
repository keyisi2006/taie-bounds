package bounds;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static bounds.ReportModel.*;

/** Emits a single self-contained interactive HTML report with zero external assets. */
final class HtmlReport {
    private static final String TEMPLATE_RESOURCE = "/bounds/report-template.html";
    private static final String PLACEHOLDER = "/*__REPORT_DATA__*/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private HtmlReport() {}

    static void write(ReportModel model, Path output) throws IOException {
        String template = loadTemplate();
        String json = JSON.writeValueAsString(payload(model))
                .replace("</", "<\\/")
                .replace("<!--", "<\\!--");
        String html = template.replace(PLACEHOLDER, json);
        Path abs = output.toAbsolutePath();
        if (abs.getParent() != null) Files.createDirectories(abs.getParent());
        Files.writeString(abs, html, StandardCharsets.UTF_8);
    }

    private static String loadTemplate() throws IOException {
        try (InputStream in = HtmlReport.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
            if (in == null) throw new IOException("Missing HTML template resource " + TEMPLATE_RESOURCE);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> payload(ReportModel model) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("title", model.title);
        root.put("generatedAt", LocalDateTime.now().format(TIME));
        root.put("suites", model.suites);

        var s = model.stats;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", s.total());
        stats.put("unsafe", s.unsafe());
        stats.put("unknown", s.unknown());
        stats.put("safe", s.safe());
        stats.put("unreachable", s.unreachable());
        stats.put("notCovered", s.notCovered());
        stats.put("safeStage2", s.safeStage2());
        stats.put("safeStage3", s.safeStage3());
        stats.put("smtTargets", s.smtTargets());
        stats.put("witnessCount", s.witnessCount());
        stats.put("verifiedWitnesses", s.verifiedWitnesses());
        stats.put("skippedWitnesses", s.skippedWitnesses());
        root.put("stats", stats);

        Map<String, List<String>> sources = new LinkedHashMap<>();
        List<Map<String, Object>> findings = new ArrayList<>(model.findings.size());
        for (int i = 0; i < model.findings.size(); i++) {
            Finding f = model.findings.get(i);
            String sourceLine = null;
            int spanStart = -1, spanEnd = -1;
            if (f.sourceFile() != null) {
                SourceFile sf = model.sources.byDisplayPath(f.sourceFile());
                if (sf != null) {
                    sources.putIfAbsent(sf.displayPath(), sf.lines());
                    if (f.line() > 0 && f.line() <= sf.lines().size()) {
                        sourceLine = sf.lines().get(f.line() - 1);
                        spanStart = f.span().start();
                        spanEnd = f.span().end();
                    }
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", i);
            item.put("suite", f.suite());
            item.put("className", f.method().className());
            item.put("simpleClass", f.method().simpleClass());
            item.put("methodShort", f.method().shortName());
            item.put("methodDisplay", f.method().display());
            item.put("methodRaw", f.method().raw());
            item.put("line", f.line());
            item.put("irLine", f.irLine());
            item.put("endLine", f.span().endLine());
            item.put("stmt", f.stmt());
            item.put("accessKind", f.accessKind());
            item.put("arrayVar", f.arrayVar());
            item.put("indexVar", f.indexVar());
            item.put("status", f.status());
            item.put("lower", f.lower());
            item.put("relativeUpper", f.relativeUpper());
            item.put("boundsText", f.status().equals("NOT_COVERED") ? "未覆盖" : formatBounds(f.lower(), f.relativeUpper()));
            item.put("dimensions", f.dimensions());
            item.put("note", f.note());
            item.put("noteText", explainNote(f.note()));
            item.put("stage", f.stage());
            item.put("summary", f.summaryText());
            item.put("sourceFile", f.sourceFile());
            item.put("sourceLine", sourceLine);
            item.put("spanStart", spanStart);
            item.put("spanEnd", spanEnd);
            boolean noDetails = f.status().equals("UNREACHABLE") || f.status().equals("NOT_COVERED");
            List<ContextView> reachableContexts = noDetails
                    ? List.of()
                    : f.contexts().stream().filter(c -> !c.status().equals("UNREACHABLE")).toList();
            int hiddenUnreachable = noDetails
                    ? 0
                    : f.contexts().size() - reachableContexts.size();
            item.put("verification", f.primaryVerification());
            item.put("contexts", renderContexts(reachableContexts));
            item.put("hiddenUnreachableContexts", hiddenUnreachable);
            item.put("witnesses", renderWitnesses(f.witnesses()));
            findings.add(item);
        }
        root.put("findings", findings);
        root.put("sources", sources);
        return root;
    }

    private static List<Map<String, Object>> renderContexts(List<ContextView> contexts) {
        List<ContextView> sorted = new ArrayList<>(contexts);
        sorted.sort(Comparator.comparingInt(c -> severityRank(c.status())));
        List<Map<String, Object>> out = new ArrayList<>(sorted.size());
        for (var c : sorted) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("context", c.context());
            m.put("contextLabel", formatContextLabel(c.context()));
            m.put("status", c.status());
            m.put("boundsText", formatBounds(c.lower(), c.relativeUpper()));
            m.put("note", c.note());
            m.put("noteText", explainNote(c.note()));
            m.put("stage", c.note().contains("smt-") ? "STAGE3" : "STAGE2");
            m.put("witness", c.witness() == null ? null : renderWitness(c.witness()));
            out.add(m);
        }
        return out;
    }

    private static int severityRank(String status) {
        return switch (status) {
            case "UNSAFE" -> 0;
            case "UNKNOWN" -> 1;
            case "SAFE" -> 2;
            default -> 3;
        };
    }

    private static List<Map<String, Object>> renderWitnesses(List<WitnessView> witnesses) {
        List<Map<String, Object>> out = new ArrayList<>(witnesses.size());
        for (var w : witnesses) out.add(renderWitness(w));
        return out;
    }

    private static Map<String, Object> renderWitness(WitnessView w) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("context", w.context());
        m.put("contextLabel", formatContextLabel(w.context()));
        m.put("entryDisplay", w.entry().display());
        m.put("javaRepro", w.javaRepro());
        m.put("rawInputs", w.rawInputs());
        m.put("index", w.index());
        m.put("length", w.length());
        m.put("violationKind", w.violationKind());
        m.put("stack", w.stackFrames().stream().map(ReportModel::formatStackFrame).toList());
        m.put("verification", w.verification());
        return m;
    }
}
