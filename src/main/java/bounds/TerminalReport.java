package bounds;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.*;

import static bounds.ReportModel.*;

/**
 * Human-focused terminal summary. Emphasizes UNSAFE (red) and UNKNOWN
 * warnings (yellow) with source snippets and Java repro code, while keeping
 * SAFE / UNREACHABLE / NOT_COVERED concise unless --all is requested.
 */
final class TerminalReport {
    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String DIM = "\u001B[2m";
    private static final String RED = "\u001B[31m";
    private static final String BRIGHT_RED = "\u001B[91m";
    private static final String YELLOW = "\u001B[33m";
    private static final String BRIGHT_YELLOW = "\u001B[93m";
    private static final String GREEN = "\u001B[32m";
    private static final String CYAN = "\u001B[36m";
    private static final String GRAY = "\u001B[90m";
    private static final String BG_RED = "\u001B[41;97;1m";
    private static final String BG_YELLOW = "\u001B[43;30;1m";
    private static final String BG_MAGENTA = "\u001B[45;97;1m";

    private final PrintStream out;
    private final boolean color;
    private final boolean showAll;

    TerminalReport(PrintStream out, boolean color, boolean showAll) {
        this.out = out;
        this.color = color;
        this.showAll = showAll;
    }

    void render(ReportModel model, Path htmlPath) {
        var s = model.stats;
        String rule = paint(GRAY, "━".repeat(76));
        out.println();
        out.println(rule);
        out.println("  " + paint(BOLD, "Tai-e Bounds · " + model.title)
                + paint(GRAY, "  (" + s.total() + " array accesses)"));
        out.println("  " + progressBar(s, 36) + "  "
                + countPill(s.unsafe(), "UNSAFE", s.unsafe() > 0 ? BRIGHT_RED + BOLD : GRAY) + "  "
                + countPill(s.unknown(), "UNKNOWN", s.unknown() > 0 ? BRIGHT_YELLOW + BOLD : GRAY) + "  "
                + countPill(s.safe(), "SAFE", GREEN) + "  "
                + countPill(s.unreachable(), "UNREACHABLE", GRAY) + "  "
                + countPill(s.notCovered(), "NOT_COVERED", s.notCovered() > 0 ? CYAN : GRAY));
        StringBuilder stageLine = new StringBuilder("  ");
        stageLine.append(paint(DIM, "Stage 2 (Octagon): "))
                .append(paint(GREEN, s.safeStage2() + " SAFE"));
        if (s.smtTargets() > 0 || s.unsafe() > 0 || s.safeStage3() > 0) {
            stageLine.append(paint(GRAY, "  │  "))
                    .append(paint(DIM, "Stage 3 (SMT): "))
                    .append(paint(CYAN, s.safeStage3() + " SAFE"))
                    .append(paint(GRAY, ", "))
                    .append(paint(s.unsafe() > 0 ? BRIGHT_RED : GRAY, s.unsafe() + " UNSAFE"));
            if (s.verifiedWitnesses() > 0 || s.skippedWitnesses() > 0) {
                stageLine.append(paint(GRAY, " ("))
                        .append(paint(CYAN, s.verifiedWitnesses() + "/" + s.witnessCount() + " JVM verified"));
                if (s.skippedWitnesses() > 0) {
                    stageLine.append(paint(GRAY, ", " + s.skippedWitnesses() + " skipped"));
                }
                stageLine.append(paint(GRAY, ")"));
            }
        }
        out.println(stageLine);
        out.println(rule);

        List<Finding> unsafes = model.findings.stream().filter(f -> f.status().equals("UNSAFE")).toList();
        List<Finding> unknowns = model.findings.stream().filter(f -> f.status().equals("UNKNOWN")).toList();
        List<Finding> safes = model.findings.stream().filter(f -> f.status().equals("SAFE")).toList();
        List<Finding> unreachables = model.findings.stream().filter(f -> f.status().equals("UNREACHABLE")).toList();

        if (!unsafes.isEmpty()) {
            out.println();
            out.println(paint(BRIGHT_RED + BOLD, "✖ ERRORS · UNSAFE (" + unsafes.size() + ")"));
            for (int i = 0; i < unsafes.size(); i++) {
                renderUnsafe(model, unsafes.get(i), i + 1);
            }
        }

        if (!unknowns.isEmpty()) {
            out.println();
            out.println(paint(BRIGHT_YELLOW + BOLD, "▲ WARNINGS · UNKNOWN (" + unknowns.size() + ")"));
            for (int i = 0; i < unknowns.size(); i++) {
                renderUnknown(model, unknowns.get(i), i + 1);
            }
        }

        if (s.notCovered() > 0) {
            out.println();
            out.println(paint(CYAN + BOLD, "◌ NOT_COVERED (" + s.notCovered() + ")"));
            out.println("  No analysis context for these methods. Check --entry and framework callbacks.");
            if (showAll) {
                for (var f : model.findings) if (f.status().equals("NOT_COVERED"))
                    out.println("  " + paint(CYAN, "[NOT_COVERED] " + f.method().shortName() + ":" + f.line())
                            + paint(GRAY, "  — " + f.summaryText()));
            }
        } else if (unsafes.isEmpty() && unknowns.isEmpty() && !safes.isEmpty()) {
            out.println();
            out.println("  " + paint(GREEN + BOLD, "✓ All reachable array accesses were proven SAFE."));
        }

        out.println();
        renderSafeSummary(safes, unreachables);

        if (htmlPath != null) {
            out.println();
            out.println("  " + paint(CYAN, "HTML report: ") + htmlPath);
        }
        out.println();
    }

    private void renderUnsafe(ReportModel model, Finding f, int ordinal) {
        String loc = locationText(f);
        String ver = f.primaryVerification();
        String verTag = switch (ver) {
            case "VERIFIED" -> " " + badge(BG_MAGENTA, "VERIFIED");
            case "" -> "";
            case "SMT_ONLY" -> " " + paint(GRAY, "[SMT_ONLY]");
            default -> " " + paint(YELLOW, "[" + ver + "]");
        };
        out.println();
        out.println("  " + badge(BG_RED, "UNSAFE") + " " + paint(GRAY, "#" + ordinal) + " "
                + paint(BOLD, f.method().shortName()) + "  " + paint(CYAN, loc) + verTag);
        if (!f.witnesses().isEmpty()) {
            WitnessView w = f.witnesses().get(0);
            String note = f.accessKind() + ": index = " + w.index() + ", length = " + w.length()
                    + " (" + w.violationKind() + ")";
            renderSnippet(model, f, BRIGHT_RED, '^', note);
            renderRepro(w);
            if (w.stackFrames().size() > 1) {
                var chain = w.stackFrames().stream().map(ReportModel::formatStackFrame).toList();
                out.println("    " + paint(DIM, "Stack:   ") + paint(GRAY, String.join(" -> ", chain)));
            }
            if (f.witnesses().size() > 1) {
                out.println("    " + paint(DIM, "More:    ")
                        + paint(GRAY, "+" + (f.witnesses().size() - 1) + " additional failing context(s)"));
            }
        } else {
            renderSnippet(model, f, BRIGHT_RED, '^', f.summaryText());
        }
        renderContextHint(f);
    }

    private void renderUnknown(ReportModel model, Finding f, int ordinal) {
        String loc = locationText(f);
        String tag = f.note().equals("-") ? "abstract-only" : f.note();
        out.println();
        out.println("  " + badge(BG_YELLOW, "WARN") + " " + paint(GRAY, "#" + ordinal) + " "
                + paint(BOLD, f.method().shortName()) + "  " + paint(CYAN, loc)
                + "  " + paint(YELLOW, "[" + tag + "]"));
        renderSnippet(model, f, BRIGHT_YELLOW, '~', f.summaryText());
        String bounds = formatBounds(f.lower(), f.relativeUpper());
        if (!bounds.equals("无有效数值界") && !bounds.equals("不可达")) {
            out.println("    " + paint(DIM, "Bounds:  ") + paint(GRAY, bounds));
        }
        renderContextHint(f);
    }

    private void renderContextHint(Finding f) {
        var reachable = f.contexts().stream().filter(c -> !c.status().equals("UNREACHABLE")).toList();
        if (reachable.size() <= 1) return;
        long safeCtx = reachable.stream().filter(c -> c.status().equals("SAFE")).count();
        long unsafeCtx = reachable.stream().filter(c -> c.status().equals("UNSAFE")).count();
        long unkCtx = reachable.stream().filter(c -> c.status().equals("UNKNOWN")).count();
        List<String> parts = new ArrayList<>();
        if (unsafeCtx > 0) parts.add(paint(BRIGHT_RED, unsafeCtx + " UNSAFE"));
        if (unkCtx > 0) parts.add(paint(BRIGHT_YELLOW, unkCtx + " UNKNOWN"));
        if (safeCtx > 0) parts.add(paint(GREEN, safeCtx + " SAFE"));
        out.println("    " + paint(DIM, "Contexts: ") + String.join(paint(GRAY, ", "), parts)
                + paint(GRAY, " (" + reachable.size() + " total)"));
    }

    private void renderSnippet(ReportModel model, Finding f, String accent, char caret, String annotation) {
        var sf = model.sources.find(f.method().className());
        if (sf == null || f.line() <= 0 || f.line() > sf.lines().size()) {
            out.println("    " + paint(accent, annotation));
            return;
        }
        Span span = f.span();
        int width = Integer.toString(span.endLine()).length();
        String pad = " ".repeat(width);
        for (int ln = Math.max(1, f.line() - 1); ln <= span.endLine(); ln++) {
            String src = sf.lines().get(ln - 1);
            String num = String.format("%" + width + "d", ln);
            if (ln < f.line()) {
                out.println("    " + paint(GRAY, num + " │ " + src));
                continue;
            }
            out.println("    " + paint(accent + BOLD, num) + paint(GRAY, " │ ") + src);
            if (span.start() < 0) {
                out.println("    " + pad + paint(GRAY, " │ ") + paint(accent, annotation));
                continue;
            }
            int start = ln == span.line() ? span.start() : src.length() - src.stripLeading().length();
            int end = ln == span.endLine() ? span.end() : src.length();
            String prefix = src.substring(0, start).replaceAll("[^\\t]", " ");
            String note = ln == span.endLine() ? " " + annotation : "";
            out.println("    " + pad + paint(GRAY, " │ ") + prefix
                    + paint(accent + BOLD, String.valueOf(caret).repeat(Math.max(0, end - start)) + note));
        }
    }

    private void renderRepro(WitnessView w) {
        String[] lines = w.javaRepro().split("\n");
        for (int i = 0; i < lines.length; i++) {
            String label = i == 0 ? "Repro:   " : "         ";
            out.println("    " + paint(DIM, label) + paint(CYAN, lines[i]));
        }
    }

    private void renderSafeSummary(List<Finding> safes, List<Finding> unreachables) {
        List<Finding> smtSafes = safes.stream().filter(f -> f.stage().equals("STAGE3")).toList();
        out.println(paint(GREEN + BOLD, "✓ SAFE (" + safes.size() + ")")
                + paint(GRAY, "  [Stage 2 Octagon: " + (safes.size() - smtSafes.size())
                + ", Stage 3 SMT: " + smtSafes.size() + "]")
                + (unreachables.isEmpty() ? "" : paint(GRAY, "  ·  UNREACHABLE (" + unreachables.size() + ")")));
        if (!smtSafes.isEmpty() && !showAll) {
            var names = smtSafes.stream().map(f -> f.method().shortName() + ":" + f.line()).distinct().toList();
            out.println("  " + paint(DIM, "Proved by Stage 3 SMT: ") + paint(CYAN, String.join(", ", names)));
        }
        if (showAll) {
            for (var f : safes) {
                String badge = f.stage().equals("STAGE3") ? paint(CYAN, "[SMT]    ") : paint(GREEN, "[Octagon]");
                out.println("  " + badge + " " + f.method().shortName() + ":" + f.line()
                        + paint(GRAY, "  — " + f.summaryText()));
            }
            for (var f : unreachables) {
                out.println("  " + paint(GRAY, "[UNREACH] " + f.method().shortName() + ":" + f.line()
                        + "  — " + f.summaryText()));
            }
        } else {
            out.println("  " + paint(GRAY, "Pass --all to list SAFE, UNREACHABLE and NOT_COVERED accesses."));
        }
    }

    private String locationText(Finding f) {
        String file = f.sourceFile() != null ? f.sourceFile() : f.method().simpleClass() + ".java";
        String origin = f.line() == f.irLine() ? "" : ", IR L" + f.irLine();
        return file + ":" + f.line() + " (stmt #" + f.stmt() + origin + ")";
    }

    private String progressBar(Stats s, int width) {
        if (s.total() == 0) return "[" + " ".repeat(width) + "]";
        // Reserve one cell for each nonempty category, then apportion the rest.
        int units = width - Integer.signum(s.unsafe()) - Integer.signum(s.unknown())
                - Integer.signum(s.safe()) - Integer.signum(s.unreachable()) - Integer.signum(s.notCovered());
        int r = Math.round(units * (float) s.unsafe() / s.total());
        int y = Math.round(units * (float) (s.unsafe() + s.unknown()) / s.total());
        int g = Math.round(units * (float) (s.unsafe() + s.unknown() + s.safe()) / s.total());
        int u = Math.round(units * (float) (s.total() - s.notCovered()) / s.total());
        return paint(GRAY, "[")
                + paint(RED, "█".repeat(r + Integer.signum(s.unsafe())))
                + paint(YELLOW, "█".repeat(y - r + Integer.signum(s.unknown())))
                + paint(GREEN, "█".repeat(g - y + Integer.signum(s.safe())))
                + paint(GRAY, "░".repeat(u - g + Integer.signum(s.unreachable())))
                + paint(CYAN, "▒".repeat(units - u + Integer.signum(s.notCovered())))
                + paint(GRAY, "]");
    }

    private String countPill(int n, String label, String ansi) {
        return paint(ansi, n + " " + label);
    }

    private String badge(String bgAnsi, String label) {
        return color ? bgAnsi + " " + label + " " + RESET : "[" + label + "]";
    }

    private String paint(String ansi, String text) {
        return color ? ansi + text + RESET : text;
    }
}
