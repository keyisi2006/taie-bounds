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
    /** Lines are 1-based. Offsets are 0-based, with an exclusive end. */
    record Span(int line, int start, int endLine, int end) {
        static Span lineOnly(int line) { return new Span(line, -1, line, -1); }
    }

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

    record Finding(String suite, MethodSig method, int irLine, int stmt, String accessKind,
                   String arrayVar, String indexVar, String status, String lower, String relativeUpper,
                   int dimensions, String note, String stage, String summaryText,
                   String sourceFile, Span span, List<ContextView> contexts, List<WitnessView> witnesses) {
        int line() { return span.line(); }

        Finding located(Span location) {
            return new Finding(suite, method, irLine, stmt, accessKind, arrayVar, indexVar,
                    status, lower, relativeUpper, dimensions, note, stage, summaryText, sourceFile,
                    location, contexts, witnesses);
        }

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
                    sf == null ? null : sf.displayPath, Span.lineOnly(line), ctxs, ws));
        }
        Map<MethodSig, List<Finding>> byMethod = new LinkedHashMap<>();
        for (Finding f : suiteFindings)
            byMethod.computeIfAbsent(f.method, k -> new ArrayList<>()).add(f);
        byMethod.forEach((method, group) -> {
            var spans = sources.locate(method, group);
            for (Finding f : group) {
                Span span = spans.get(f.stmt);
                out.add(span == null ? f : f.located(span));
            }
        });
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
        int marker = note.indexOf("smt-");
        if (marker >= 0) {
            int end = note.indexOf('+', marker);
            String reason = note.substring(marker + 4, end < 0 ? note.length() : end);
            return switch (reason) {
                case "sat" -> "Stage 3 符号执行求得具体越界输入模型";
                case "unsat" -> "Stage 3 有界路径完整枚举，全部越界查询均为 UNSAT";
                case "object-input" -> "入口对象或构造器接收者可能有未枚举的子类或堆状态";
                case "opaque-call" -> "执行路径经过 native 或未建模的外部方法调用";
                case "no-path" -> "完备枚举未到达越界检查（通常先触发空指针等前置异常）";
                case "loop-limit" -> "超过单次调用循环回边展开上限，为保证可靠性保持 UNKNOWN";
                case "depth-limit" -> "超过符号调用栈深度上限，为保证可靠性保持 UNKNOWN";
                case "step-limit" -> "超过单目标符号执行步数预算，保持 UNKNOWN";
                case "timeout" -> "Z3 SMT 求解超时，保持 UNKNOWN";
                case "class-initializer" -> "涉及隐式类初始化顺序，仅用于构造反例而不作通用安全证明";
                case "static-input" -> "读取了未初始化的可变静态字段，外部入口可能观察到先前写入";
                case "verify-mismatch" -> "隔离 JVM 重放未能复现目标越界异常，已自动降级为 UNKNOWN";
                case "unavailable" -> "未加载到 JavaSMT / Z3 原生库";
                case "oom-handler" -> "程序可能捕获内存分配失败，符号执行未枚举资源耗尽路径";
                case "dynamic-call" -> "无法解析 invokedynamic 动态调用目标";
                case "interface-initializer" -> "父接口可能包含未建模的初始化副作用";
                case "library-initializer" -> "外部类的初始化逻辑不可用";
                case "initializer-exception" -> "类初始化异常的传播未完整建模";
                case "missing-class", "field" -> "类层次或字段信息不完整，无法可靠解析";
                case "multi-array" -> "不支持同时分配多个维度的数组";
                case "reference-array-input" -> "无法枚举输入引用数组的运行时类型和元素";
                case "reference-array-load" -> "无法解析外部引用数组中的元素";
                case "missing-array" -> "缺少符号数组的内容或长度";
                case "input-limit" -> "参数别名和构造方式超过枚举上限";
                case "abstract-entry", "parameter" -> "无法构造完整的入口参数或接收者";
                case "numeric-type", "conversion" -> "数值类型或转换超出 32 位整数模型";
                case "literal", "binary", "comparison", "expression", "statement" -> "存在未支持的 IR 操作 (" + reason + ")";
                case "call-context", "continuation", "return" -> "缺少可用的调用上下文、后继或返回值";
                case "expected-int", "expected-reference", "undefined-variable" -> "符号值缺失或类型与指令不匹配";
                case "interrupted" -> "符号求解被中断";
                case "solver-error" -> "求解器未能完成查询";
                default -> "符号执行未完成 (" + reason + ")";
            };
        }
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

        private static String allocateArray(String element, int length) {
            int brackets = element.indexOf('[');
            if (brackets < 0) return "new " + element + "[" + length + "]";
            return "new " + element.substring(0, brackets) + "[" + length + "]" + element.substring(brackets);
        }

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
                    expr = allocateArray(simpleElem, len);
                } else {
                    List<String> elems = new ArrayList<>(len);
                    for (int i = 0; i < len; i++) {
                        elems.add(elemType.endsWith("[]")
                                ? render(node.get(i), elemType, path + "[" + i + "]", false)
                                : formatScalar(node.get(i), elemType, true));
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
                    if (!vars.containsKey(target)) throw new IllegalArgumentException("Unknown alias " + target);
                    return vars.get(target);
                }
                if (node.has("length")) {
                    String elemType = expectedType.endsWith("[]")
                            ? expectedType.substring(0, expectedType.length() - 2) : "int";
                    String simpleElem = simpleType(elemType);
                    int len = node.get("length").asInt();
                    String var = allocVar(path);
                    String comment = len > WitnessReplay.MAX_ARRAY_LENGTH
                            ? " // ~" + ((long) len * 4 / (1024 * 1024)) + " MiB" : "";
                    lines.add(simpleElem + "[] " + var + " = " + allocateArray(simpleElem, len) + ";" + comment);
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
                        index.register(cwd, dir.toAbsolutePath().normalize(), file);
                    }
                } catch (IOException ignored) {
                }
            }
            return index;
        }

        private void register(Path cwd, Path root, Path file) {
            try {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                Path abs = file.toAbsolutePath().normalize();
                Path baseDir = abs.startsWith(cwd) ? cwd : root;
                String relative = baseDir.relativize(abs).toString().replace('\\', '/');
                String display = relative;
                for (int n = 2; byPath.containsKey(display); n++) {
                    if (byPath.get(display).path().equals(abs)) return;
                    display = "source-" + n + "/" + relative;
                }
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

        private final Map<Path, JavaAccessMap> parsed = new HashMap<>();

        Map<Integer, Span> locate(MethodSig method, List<Finding> group) {
            SourceFile source = find(method.className);
            if (source == null) return Map.of();
            var map = parsed.computeIfAbsent(source.path, ignored -> JavaAccessMap.parse(source));
            return map.locate(method, group);
        }
    }
}
