package bounds;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Human-oriented view model assembled from a report TSV triplet
 * (.tsv, .contexts.tsv, .witnesses.tsv) and optional Java source directories.
 */
final class ReportModel {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PACKAGE_DECL = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;");
    private static final Pattern TYPE_DECL = Pattern.compile(
            "(?:^|\\s)(?:class|interface|enum|record)\\s+([A-Za-z_$][\\w$]*)\\b");

    record MethodSig(String raw, String className, String simpleClass, String returnType,
                     String methodName, List<String> paramTypes) {
        String shortName() { return simpleClass + "." + methodName; }

        String display() {
            var args = paramTypes.stream().map(ReportModel::simpleType).toList();
            return simpleClass + "." + methodName + "(" + String.join(", ", args) + ")";
        }

        static MethodSig parse(String sig) {
            if (!sig.startsWith("<") || !sig.endsWith(">")) {
                return new MethodSig(sig, sig, sig, "", sig, List.of());
            }
            String body = sig.substring(1, sig.length() - 1);
            int colon = body.indexOf(": ");
            String cls = body.substring(0, colon);
            String simple = cls.contains(".") ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
            String sub = body.substring(colon + 2);
            int open = sub.indexOf('('), close = sub.lastIndexOf(')');
            int space = sub.lastIndexOf(' ', open);
            String ret = sub.substring(0, space);
            String name = sub.substring(space + 1, open);
            String rawParams = sub.substring(open + 1, close).trim();
            List<String> params = rawParams.isEmpty() ? List.of() : Arrays.asList(rawParams.split(","));
            return new MethodSig(sig, cls, simple, ret, name, params);
        }
    }

    record SourceFile(String displayPath, Path path, List<String> lines) {}
    record Span(int start, int end) {}

    record WitnessView(String context, MethodSig entry, String rawInputs, String javaRepro,
                       int index, int length, List<String> stackFrames, String verification) {
        String violationKind() {
            if (index < 0) return "负下标越界 (index < 0)";
            if (index >= length) return "上界越界 (index >= length)";
            return "数组下标越界";
        }
    }

    record ContextView(String context, String status, String lower, String relativeUpper,
                       int dimensions, String note, WitnessView witness) {}

    record Finding(String suite, MethodSig method, int line, int stmt, String accessKind,
                   String arrayVar, String indexVar, String status, String lower, String relativeUpper,
                   int dimensions, String note, String stage, String summaryText,
                   String sourceFile, Span span, List<ContextView> contexts, List<WitnessView> witnesses) {
        int severityRank() {
            return switch (status) {
                case "UNSAFE" -> 0;
                case "UNKNOWN" -> 1;
                case "NOT_COVERED" -> 2;
                case "SAFE" -> 3;
                default -> 4;
            };
        }

        String primaryVerification() {
            if (witnesses.isEmpty()) return "";
            for (var w : witnesses) if (w.verification.equals("VERIFIED")) return "VERIFIED";
            return witnesses.get(0).verification;
        }
    }

    record Stats(int total, int unsafe, int unknown, int safe, int unreachable, int notCovered,
                 int safeStage2, int safeStage3, int smtTargets,
                 int witnessCount, int verifiedWitnesses, int skippedWitnesses) {}

    final String title;
    final List<String> suites;
    final List<Finding> findings;
    final SourceIndex sources;
    final Stats stats;

    private ReportModel(String title, List<String> suites, List<Finding> findings, SourceIndex sources) {
        this.title = title;
        this.suites = List.copyOf(suites);
        this.findings = List.copyOf(findings);
        this.sources = sources;
        this.stats = computeStats(findings);
    }

    static ReportModel load(String title, Map<String, Path> suiteReports, List<Path> sourceDirs) throws IOException {
        var sources = SourceIndex.scan(sourceDirs);
        List<Finding> all = new ArrayList<>();
        for (var entry : suiteReports.entrySet()) {
            loadSuite(entry.getKey(), entry.getValue(), sources, all);
        }
        // Severity-first ordering: UNSAFE -> UNKNOWN -> NOT_COVERED -> SAFE -> UNREACHABLE.
        all.sort(Comparator.comparingInt(Finding::severityRank)
                .thenComparing(Finding::suite)
                .thenComparing(f -> f.method.className)
                .thenComparingInt(Finding::line)
                .thenComparingInt(Finding::stmt));
        return new ReportModel(title, new ArrayList<>(suiteReports.keySet()), all, sources);
    }

    private static void loadSuite(String suite, Path reportFile, SourceIndex sources,
                                  List<Finding> out) throws IOException {
        Path abs = reportFile.toAbsolutePath();
        String stem = abs.getFileName().toString().replaceFirst("\\.tsv$", "");
        Path contextsFile = abs.resolveSibling(stem + ".contexts.tsv");
        Path witnessesFile = abs.resolveSibling(stem + ".witnesses.tsv");

        Map<String, List<WitnessView>> witnessesBySiteCtx = new LinkedHashMap<>();
        Map<String, List<WitnessView>> witnessesBySite = new LinkedHashMap<>();
        if (Files.isRegularFile(witnessesFile)) {
            for (String[] cols : readTsv(witnessesFile)) {
                if (cols.length < 11) continue;
                String siteKey = cols[0] + "#" + cols[2];
                String ctxKey = siteKey + "@" + cols[4];
                var entry = MethodSig.parse(cols[5]);
                int idx = Integer.parseInt(cols[7]);
                int len = Integer.parseInt(cols[8]);
                List<String> frames = cols[9].isEmpty() ? List.of() : Arrays.asList(cols[9].split(" -> "));
                String repro = formatRepro(entry, cols[6]);
                var w = new WitnessView(cols[4], entry, cols[6], repro, idx, len, frames, cols[10]);
                witnessesBySiteCtx.computeIfAbsent(ctxKey, k -> new ArrayList<>()).add(w);
                witnessesBySite.computeIfAbsent(siteKey, k -> new ArrayList<>()).add(w);
            }
        }

        Map<String, List<ContextView>> contextsBySite = new LinkedHashMap<>();
        if (Files.isRegularFile(contextsFile)) {
            for (String[] cols : readTsv(contextsFile)) {
                if (cols.length < 12) continue;
                String siteKey = cols[0] + "#" + cols[2];
                String ctx = cols[11];
                var ws = witnessesBySiteCtx.getOrDefault(siteKey + "@" + ctx, List.of());
                var w = ws.isEmpty() ? null : ws.get(0);
                contextsBySite.computeIfAbsent(siteKey, k -> new ArrayList<>())
                        .add(new ContextView(ctx, cols[6], cols[7], cols[8],
                                Integer.parseInt(cols[9]), cols[10], w));
            }
        }

        List<Finding> suiteFindings = new ArrayList<>();
        for (String[] cols : readTsv(abs)) {
            if (cols.length < 11) continue;
            var method = MethodSig.parse(cols[0]);
            int line = Integer.parseInt(cols[1]);
            int stmt = Integer.parseInt(cols[2]);
            String kind = cols[3];
            String arrayVar = cols[4];
            String indexVar = cols[5];
            String status = cols[6];
            String lower = cols[7];
            String relUpper = cols[8];
            int dims = Integer.parseInt(cols[9]);
            String note = cols[10];
            // Older reports used UNREACHABLE for methods without a context.
            if (status.equals("UNREACHABLE") && note.equals("no-context")) status = "NOT_COVERED";
            String siteKey = cols[0] + "#" + cols[2];
            var ctxs = List.copyOf(contextsBySite.getOrDefault(siteKey, List.of()));
            var ws = List.copyOf(witnessesBySite.getOrDefault(siteKey, List.of()));
            String stage = classifyStage(status, note);
            String summary = describeFinding(status, kind, lower, relUpper, note, ws);
            var sf = sources.find(method.className);
            suiteFindings.add(new Finding(suite, method, line, stmt, kind, arrayVar, indexVar, status,
                    lower, relUpper, dims, note, stage, summary,
                    sf == null ? null : sf.displayPath, new Span(-1, -1), ctxs, ws));
        }
        assignSpans(suiteFindings, sources);
        out.addAll(suiteFindings);
    }

    /** Assign source column spans per (file, line) in IR statement order so duplicate
     * syntactic accesses on one line (e.g. a[0] < 0 ... a[a[0]]) map to distinct spans. */
    private static void assignSpans(List<Finding> findings, SourceIndex sources) {
        Map<String, List<Integer>> byLine = new LinkedHashMap<>();
        for (int i = 0; i < findings.size(); i++) {
            Finding f = findings.get(i);
            if (f.sourceFile == null || f.line <= 0) continue;
            byLine.computeIfAbsent(f.sourceFile + ":" + f.line, k -> new ArrayList<>()).add(i);
        }
        for (List<Integer> indices : byLine.values()) {
            indices.sort(Comparator.comparingInt(idx -> findings.get(idx).stmt));
            Finding first = findings.get(indices.get(0));
            SourceFile sf = sources.byDisplayPath(first.sourceFile);
            if (sf == null || first.line > sf.lines().size()) continue;
            String srcLine = sf.lines().get(first.line - 1);
            Set<String> claimed = new HashSet<>();
            for (int idx : indices) {
                Finding f = findings.get(idx);
                Span sp = SourceIndex.accessSpan(srcLine, f.arrayVar, f.indexVar, f.accessKind, claimed);
                claimed.add(f.accessKind + ":" + sp.start() + ":" + sp.end());
                findings.set(idx, new Finding(f.suite, f.method, f.line, f.stmt, f.accessKind,
                        f.arrayVar, f.indexVar, f.status, f.lower, f.relativeUpper, f.dimensions,
                        f.note, f.stage, f.summaryText, f.sourceFile, sp, f.contexts, f.witnesses));
            }
        }
    }

    private static List<String[]> readTsv(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<String[]> rows = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.isBlank()) rows.add(line.split("\t", -1));
        }
        return rows;
    }

    private static Stats computeStats(List<Finding> findings) {
        int unsafe = 0, unknown = 0, safe = 0, unreachable = 0, notCovered = 0;
        int safeS2 = 0, safeS3 = 0, smtTargets = 0;
        int witnesses = 0, verified = 0, skipped = 0;
        for (var f : findings) {
            switch (f.status) {
                case "UNSAFE" -> unsafe++;
                case "UNKNOWN" -> unknown++;
                case "SAFE" -> {
                    safe++;
                    if (f.stage.equals("STAGE3")) safeS3++;
                    else safeS2++;
                }
                case "UNREACHABLE" -> unreachable++;
                case "NOT_COVERED" -> notCovered++;
                default -> throw new IllegalArgumentException("Unknown bounds status " + f.status);
            }
            if (f.note.contains("smt-")) smtTargets++;
            for (var w : f.witnesses) {
                witnesses++;
                if (w.verification.equals("VERIFIED")) verified++;
                else if (w.verification.startsWith("SKIPPED:")) skipped++;
            }
        }
        return new Stats(findings.size(), unsafe, unknown, safe, unreachable, notCovered,
                safeS2, safeS3, smtTargets, witnesses, verified, skipped);
    }

    private static String classifyStage(String status, String note) {
        if (status.equals("NOT_COVERED")) return "NONE";
        if (note.contains("smt-")) return "STAGE3";
        return "STAGE2";
    }

    static String formatBounds(String lower, String relativeUpper) {
        if (lower.equals("-") || relativeUpper.equals("-")) return "不可达";
        long lo = Long.parseLong(lower), hi = Long.parseLong(relativeUpper);
        boolean hasLower = lo > Integer.MIN_VALUE;
        // Stage 2 computes max(index - length) = Integer.MAX_VALUE - min(length)
        // when index has no relation to length; treat near-MAX_VALUE values as unbounded.
        boolean hasUpper = hi < Integer.MAX_VALUE / 2;
        if (!hasLower && !hasUpper) return "无有效数值界";
        String hiPart = !hasUpper ? ""
                : hi == 0 ? "length"
                : hi < 0 ? "length - " + (-hi)
                : "length + " + hi;
        if (!hasUpper) return "index >= " + lo;
        if (!hasLower) return "index <= " + hiPart;
        return lo + " <= index <= " + hiPart;
    }

    static String explainNote(String note) {
        if (note == null || note.isEmpty() || note.equals("-")) {
            return "抽象解释未证明安全（未启用 Stage 3 SMT 精化）";
        }
        if (note.contains("smt-sat")) return "Stage 3 符号执行求得具体越界输入模型";
        if (note.contains("smt-unsat")) return "Stage 3 有界路径完整枚举，全部越界查询均为 UNSAT";
        if (note.contains("smt-object-input")) return "入口包含外部对象/接口参数，无法枚举所有外部实现与任意堆状态";
        if (note.contains("smt-opaque-call")) return "执行路径经过 native 或未建模的外部方法调用";
        if (note.contains("smt-no-path")) return "完备枚举未到达越界检查（通常先触发空指针等前置异常）";
        if (note.contains("smt-loop-limit")) return "超过单次调用循环回边展开上限，为保证可靠性保持 UNKNOWN";
        if (note.contains("smt-depth-limit")) return "超过符号调用栈深度上限，为保证可靠性保持 UNKNOWN";
        if (note.contains("smt-step-limit")) return "超过单目标符号执行步数预算，保持 UNKNOWN";
        if (note.contains("smt-timeout")) return "Z3 SMT 求解超时，保持 UNKNOWN";
        if (note.contains("smt-class-initializer")) return "涉及隐式类初始化顺序，仅用于构造反例而不作通用安全证明";
        if (note.contains("smt-static-input")) return "读取了未初始化的可变静态字段，外部入口可能观察到先前写入";
        if (note.contains("smt-verify-mismatch")) return "隔离 JVM 重放未能复现目标越界异常，已自动降级为 UNKNOWN";
        if (note.contains("smt-unavailable")) return "未加载到 JavaSMT / Z3 原生库";
        if (note.contains("dimension-cap")) return "达到单上下文 Octagon 最大维度上限 (48)";
        if (note.contains("intra-fallback")) return "过程间预算超限，已保守回退单方法分析 (" + note + ")";
        if (note.equals("no-context")) return "所属方法没有分析上下文，请检查入口和回调是否完整";
        return note;
    }

    private static String describeFinding(String status, String kind, String lower, String relUpper,
                                          String note, List<WitnessView> witnesses) {
        String op = kind.equals("write") ? "数组写入" : "数组读取";
        return switch (status) {
            case "UNSAFE" -> {
                if (witnesses.isEmpty()) yield op + "存在越界路径";
                var w = witnesses.get(0);
                yield op + w.violationKind() + "：index = " + w.index + ", length = " + w.length;
            }
            case "UNKNOWN" -> explainNote(note);
            case "SAFE" -> note.contains("smt-unsat")
                    ? "Stage 3 完备 BV32 符号枚举证明安全 (UNSAT)"
                    : "Stage 2 证明 " + formatBounds(lower, relUpper);
            case "NOT_COVERED" -> "所属方法没有分析上下文，无法判断该访问是否可达或安全";
            default -> "已分析所属方法，但所有已分析的上下文都无法到达该语句";
        };
    }

    static String formatContextLabel(String raw) {
        if (raw.equals("ROOT")) return "入口直接调用 (ROOT)";
        if (raw.equals("*")) return "合并上下文 (K=0)";
        if (raw.equals("INTRA")) return "过程内分析 (INTRA)";
        String[] parts = raw.split(" -> ");
        List<String> nice = new ArrayList<>(parts.length);
        for (String p : parts) {
            int at = p.indexOf('@');
            String sigPart = at < 0 ? p : p.substring(0, at);
            String suffix = at < 0 ? "" : p.substring(at);
            int lOpen = suffix.indexOf("(L");
            String lineTag = lOpen >= 0 ? ":" + suffix.substring(lOpen + 2, suffix.length() - 1) : "";
            nice.add(MethodSig.parse(sigPart).shortName() + lineTag);
        }
        return String.join(" -> ", nice);
    }

    static String formatStackFrame(String frame) {
        int at = frame.indexOf('@');
        return at < 0 ? frame : frame.substring(0, at);
    }

    static String simpleType(String type) {
        if (type.endsWith("[]")) return simpleType(type.substring(0, type.length() - 2)) + "[]";
        int dot = type.lastIndexOf('.');
        return dot < 0 ? type : type.substring(dot + 1);
    }

    /** Translate witness JSON inputs into concise, readable Java reproduction code. */
    static String formatRepro(MethodSig entry, String inputsJson) {
        try {
            JsonNode root = JSON.readTree(inputsJson);
            Set<String> aliasedPaths = new HashSet<>();
            collectAliases(root, aliasedPaths);

            var gen = new ReproBuilder(aliasedPaths);
            String receiverExpr = null;
            if (!entry.methodName.equals("<init>") && !entry.methodName.equals("<clinit>") && root.has("this")) {
                receiverExpr = gen.render(root.get("this"), entry.className, "this", true);
            }
            JsonNode argsNode = root.get("args");
            List<String> argExprs = new ArrayList<>();
            for (int i = 0; i < entry.paramTypes.size(); i++) {
                JsonNode argNode = argsNode != null && i < argsNode.size() ? argsNode.get(i) : null;
                argExprs.add(gen.render(argNode, entry.paramTypes.get(i), "args[" + i + "]", false));
            }
            String call;
            if (entry.methodName.equals("<clinit>")) {
                call = "Class.forName(\"" + entry.className + "\");";
            } else if (entry.methodName.equals("<init>")) {
                call = "new " + entry.simpleClass + "(" + String.join(", ", argExprs) + ");";
            } else if (receiverExpr != null) {
                call = receiverExpr + "." + entry.methodName + "(" + String.join(", ", argExprs) + ");";
            } else {
                call = entry.simpleClass + "." + entry.methodName + "(" + String.join(", ", argExprs) + ");";
            }
            gen.lines.add(call);
            return String.join("\n", gen.lines);
        } catch (Exception e) {
            return inputsJson;
        }
    }

    private static void collectAliases(JsonNode node, Set<String> aliases) {
        if (node == null) return;
        if (node.isObject()) {
            if (node.has("alias")) aliases.add(node.get("alias").asText());
            node.elements().forEachRemaining(child -> collectAliases(child, aliases));
        } else if (node.isArray()) {
            node.elements().forEachRemaining(child -> collectAliases(child, aliases));
        }
    }

    private static final class ReproBuilder {
        final Set<String> aliased;
        final List<String> lines = new ArrayList<>();
        final Map<String, String> vars = new HashMap<>();
        int nextId;

        ReproBuilder(Set<String> aliased) { this.aliased = aliased; }

        String render(JsonNode node, String expectedType, String path, boolean forceVar) {
            if (node == null || node.isNull()) return "null";
            if (node.isIntegralNumber() || node.isBoolean()) {
                return formatScalar(node, expectedType, false);
            }
            if (node.isArray()) {
                String elemType = expectedType.endsWith("[]")
                        ? expectedType.substring(0, expectedType.length() - 2) : "int";
                String simpleElem = simpleType(elemType);
                int len = node.size();
                boolean allDefault = true;
                for (int i = 0; i < len; i++) {
                    JsonNode el = node.get(i);
                    if (el != null && !el.isNull() && (!el.isIntegralNumber() || el.asInt() != 0)) {
                        allDefault = false;
                        break;
                    }
                }
                String expr;
                if (allDefault) {
                    expr = "new " + simpleElem + "[" + len + "]";
                } else {
                    List<String> elems = new ArrayList<>(len);
                    for (int i = 0; i < len; i++) {
                        elems.add(formatScalar(node.get(i), elemType, true));
                    }
                    expr = "new " + simpleElem + "[]{" + String.join(", ", elems) + "}";
                }
                if (forceVar || aliased.contains(path)) {
                    String var = allocVar(path);
                    lines.add(simpleElem + "[] " + var + " = " + expr + ";");
                    return var;
                }
                return expr;
            }
            if (node.isObject()) {
                if (node.has("alias")) {
                    String target = node.get("alias").asText();
                    return vars.getOrDefault(target, target);
                }
                if (node.has("length")) {
                    String elemType = expectedType.endsWith("[]")
                            ? expectedType.substring(0, expectedType.length() - 2) : "int";
                    String simpleElem = simpleType(elemType);
                    int len = node.get("length").asInt();
                    String var = allocVar(path);
                    String comment = len > WitnessReplay.MAX_ARRAY_LENGTH
                            ? " // ~" + ((long) len * 4 / (1024 * 1024)) + " MiB" : "";
                    lines.add(simpleElem + "[] " + var + " = new " + simpleElem + "[" + len + "];" + comment);
                    JsonNode elements = node.get("elements");
                    if (elements != null && elements.isObject()) {
                        var it = elements.fields();
                        while (it.hasNext()) {
                            var e = it.next();
                            lines.add(var + "[" + e.getKey() + "] = "
                                    + formatScalar(e.getValue(), elemType, false) + ";");
                        }
                    }
                    return var;
                }
                if (node.has("new")) {
                    var ctor = MethodSig.parse(node.get("new").asText());
                    JsonNode argsNode = node.get("args");
                    List<String> ctorArgs = new ArrayList<>();
                    for (int i = 0; i < ctor.paramTypes.size(); i++) {
                        JsonNode a = argsNode != null && i < argsNode.size() ? argsNode.get(i) : null;
                        ctorArgs.add(render(a, ctor.paramTypes.get(i), path + ".args[" + i + "]", false));
                    }
                    String expr = "new " + ctor.simpleClass + "(" + String.join(", ", ctorArgs) + ")";
                    if (forceVar || aliased.contains(path)) {
                        String var = allocVar(path);
                        lines.add(ctor.simpleClass + " " + var + " = " + expr + ";");
                        return var;
                    }
                    return expr;
                }
            }
            return node.toString();
        }

        private String allocVar(String path) {
            String name = path.equals("this") ? "target" : "v" + (nextId++);
            vars.put(path, name);
            return name;
        }

        private static String formatScalar(JsonNode node, String type, boolean inArrayInit) {
            if (node == null || node.isNull()) return "null";
            int value = node.isBoolean() ? (node.asBoolean() ? 1 : 0) : node.asInt();
            return switch (type) {
                case "boolean" -> (value & 1) != 0 ? "true" : "false";
                case "byte" -> inArrayInit ? Integer.toString((byte) value) : "(byte) " + (byte) value;
                case "short" -> inArrayInit ? Integer.toString((short) value) : "(short) " + (short) value;
                case "char" -> inArrayInit ? Integer.toString((char) value) : "(char) " + (int) (char) value;
                case "long" -> value + "L";
                default -> {
                    if (value == Integer.MAX_VALUE) yield "Integer.MAX_VALUE";
                    if (value == Integer.MIN_VALUE) yield "Integer.MIN_VALUE";
                    yield Integer.toString(value);
                }
            };
        }
    }

    /** Locate Java source files by class name, including package-private top-level classes. */
    static final class SourceIndex {
        private final Map<String, SourceFile> byClass = new HashMap<>();
        private final Map<String, SourceFile> byPath = new LinkedHashMap<>();

        static SourceIndex scan(List<Path> dirs) {
            var index = new SourceIndex();
            Path cwd = Path.of("").toAbsolutePath();
            for (Path dir : dirs) {
                if (!Files.isDirectory(dir)) continue;
                try (var stream = Files.walk(dir)) {
                    List<Path> files = stream.filter(p -> Files.isRegularFile(p)
                            && p.getFileName().toString().endsWith(".java"))
                            .sorted().toList();
                    for (Path file : files) {
                        index.register(cwd, file);
                    }
                } catch (IOException ignored) {
                }
            }
            return index;
        }

        private void register(Path cwd, Path file) {
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                Path abs = file.toAbsolutePath().normalize();
                String display = abs.startsWith(cwd) ? cwd.relativize(abs).toString().replace('\\', '/')
                        : file.getFileName().toString();
                var sf = new SourceFile(display, abs, lines);
                byPath.putIfAbsent(display, sf);

                String pkg = "";
                for (String line : lines) {
                    Matcher pm = PACKAGE_DECL.matcher(line);
                    if (pm.find()) {
                        pkg = pm.group(1);
                        break;
                    }
                }
                String prefix = pkg.isEmpty() ? "" : pkg + ".";
                String base = file.getFileName().toString().replaceFirst("\\.java$", "");
                byClass.putIfAbsent(prefix + base, sf);
                for (String line : lines) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue;
                    Matcher tm = TYPE_DECL.matcher(line);
                    while (tm.find()) {
                        byClass.putIfAbsent(prefix + tm.group(1), sf);
                    }
                }
            } catch (IOException ignored) {
            }
        }

        SourceFile find(String className) {
            SourceFile direct = byClass.get(className);
            if (direct != null) return direct;
            int dollar = className.indexOf('$');
            if (dollar > 0) return byClass.get(className.substring(0, dollar));
            return null;
        }

        SourceFile byDisplayPath(String path) { return byPath.get(path); }

        Collection<SourceFile> allFiles() { return byPath.values(); }

        /** Best-effort column span of the array access expression on a source line. */
        static Span accessSpan(String line, String arrayVar, String indexVar,
                               String accessKind, Set<String> claimed) {
            if (line == null || line.isEmpty()) return new Span(0, 0);
            List<Span> candidates = new ArrayList<>();
            if (arrayVar != null && !arrayVar.startsWith("%") && !arrayVar.startsWith("$")) {
                var p = Pattern.compile("\\b" + Pattern.quote(arrayVar) + "\\s*\\[");
                Matcher m = p.matcher(line);
                while (m.find()) {
                    int end = closingBracket(line, line.indexOf('[', m.start()));
                    if (end > m.start()) candidates.add(new Span(m.start(), end + 1));
                }
            }
            if (candidates.isEmpty()) {
                // Fall back to indexing brackets (skipping array types like int[] and new T[n]).
                for (int i = 0; i < line.length(); i++) {
                    if (line.charAt(i) != '[') continue;
                    int close = closingBracket(line, i);
                    if (close <= i + 1) continue;
                    String before = line.substring(0, i).trim();
                    if (before.matches(".*\\bnew\\s+[\\w.$]+")) continue;
                    int start = i - 1;
                    while (start >= 0 && (Character.isJavaIdentifierPart(line.charAt(start))
                            || line.charAt(start) == '.' || line.charAt(start) == ')' || line.charAt(start) == '(')) {
                        start--;
                    }
                    candidates.add(new Span(start + 1, close + 1));
                }
            }
            if (candidates.size() == 1) return candidates.get(0);
            if (candidates.size() > 1) return pickBestSpan(line, candidates, indexVar, accessKind, claimed);
            int lead = 0;
            while (lead < line.length() && Character.isWhitespace(line.charAt(lead))) lead++;
            return new Span(lead, line.trim().length() + lead);
        }

        private static Span pickBestSpan(String line, List<Span> spans, String indexVar,
                                         String accessKind, Set<String> claimed) {
            // Post-order (smaller end first, then smaller start) matches Java evaluation order:
            // left-to-right and inner array access before enclosing outer access.
            List<Span> ordered = new ArrayList<>(spans);
            ordered.sort(Comparator.comparingInt(Span::end).thenComparingInt(Span::start));

            String lit = indexVar != null && indexVar.startsWith("%ci") ? indexVar.substring(3) : null;
            boolean constTemp = indexVar != null && indexVar.startsWith("%c") && lit == null;
            boolean namedIdx = indexVar != null && !indexVar.startsWith("%") && !indexVar.startsWith("$");
            Span best = ordered.get(0);
            int bestScore = Integer.MIN_VALUE;
            for (Span sp : ordered) {
                int open = line.indexOf('[', sp.start());
                String inside = open >= 0 && sp.end() > open + 1
                        ? line.substring(open + 1, sp.end() - 1).trim() : "";
                int score = 0;
                if (lit != null && inside.equals(lit)) score += 100;
                if (constTemp && inside.matches("-?\\d+")) score += 80;
                if (namedIdx && inside.equals(indexVar)) score += 100;
                if (indexVar != null && indexVar.startsWith("%v")
                        && inside.matches(".*[+\\-*/%&|^?:().\\[].*")) {
                    score += 20;
                }
                String after = line.substring(sp.end()).trim();
                boolean lhsAssign = after.startsWith("=") && !after.startsWith("==");
                if ("write".equals(accessKind) && lhsAssign) score += 50;
                if ("read".equals(accessKind) && !lhsAssign) score += 25;
                if (claimed != null && claimed.contains(accessKind + ":" + sp.start() + ":" + sp.end())) {
                    score -= 60;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = sp;
                }
            }
            return best;
        }

        private static int closingBracket(String line, int open) {
            if (open < 0) return -1;
            int depth = 0;
            for (int i = open; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '[') depth++;
                else if (c == ']' && --depth == 0) return i;
            }
            return -1;
        }
    }
}
