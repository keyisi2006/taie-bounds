package bounds;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * CLI entry point for rendering human-readable terminal diagnostics and
 * single-file interactive HTML reports from one or more bounds TSV reports.
 */
public final class ReportRenderer {
    private ReportRenderer() {}

    public static void main(String[] args) throws Exception {
        Map<String, Path> suites = new LinkedHashMap<>();
        List<Path> sourceDirs = new ArrayList<>();
        Path htmlOut = null;
        String title = null;
        boolean printTerminal = false;
        boolean showAll = false;
        String colorMode = "auto";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--html" -> htmlOut = Path.of(requireArg(args, ++i, "--html"));
                case "--sources" -> {
                    String raw = requireArg(args, ++i, "--sources");
                    for (String part : raw.split("[" + File.pathSeparator + ",]")) {
                        if (!part.isBlank()) sourceDirs.add(Path.of(part.trim()));
                    }
                }
                case "--title" -> title = requireArg(args, ++i, "--title");
                case "--terminal" -> printTerminal = true;
                case "--all" -> showAll = true;
                case "--color" -> colorMode = requireArg(args, ++i, "--color");
                case "--suite" -> {
                    String spec = requireArg(args, ++i, "--suite");
                    int eq = spec.indexOf('=');
                    if (eq <= 0) throw new IllegalArgumentException("Expected --suite Name=path/to/report.tsv");
                    suites.put(spec.substring(0, eq), Path.of(spec.substring(eq + 1)));
                }
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Unknown option: " + args[i]);
                    }
                    Path file = Path.of(args[i]);
                    String name = file.getFileName().toString().replaceFirst("\\.tsv$", "");
                    suites.put(name, file);
                }
            }
        }
        if (suites.isEmpty()) {
            System.err.println("Usage: bounds.ReportRenderer <report.tsv> [--suite Name=file.tsv ...]"
                    + " [--sources dir] [--html out.html] [--terminal] [--all] [--color auto|always|never]");
            System.exit(2);
        }
        if (sourceDirs.isEmpty()) {
            Path defaultExamples = Path.of("examples");
            if (Files.isDirectory(defaultExamples)) sourceDirs.add(defaultExamples);
        }
        if (title == null) {
            title = suites.size() == 1 ? suites.keySet().iterator().next()
                    : "All Suites (" + suites.size() + ")";
        }
        if (htmlOut == null && !printTerminal) {
            printTerminal = true;
        }

        ReportModel model = ReportModel.load(title, suites, sourceDirs);
        if (htmlOut != null) {
            HtmlReport.write(model, htmlOut);
        }
        if (printTerminal) {
            boolean useColor = resolveColor(colorMode);
            new TerminalReport(System.out, useColor, showAll).render(model, htmlOut);
        } else if (htmlOut != null) {
            System.out.println("HTML report: " + htmlOut.toAbsolutePath());
        }
    }

    private static String requireArg(String[] args, int index, String flag) {
        if (index >= args.length) throw new IllegalArgumentException("Missing value for " + flag);
        return args[index];
    }

    private static boolean resolveColor(String mode) {
        if (mode.equals("always")) return true;
        if (mode.equals("never")) return false;
        if (System.getenv("NO_COLOR") != null) return false;
        if (System.console() != null) return true;
        String term = System.getenv("TERM");
        return term != null && !term.isEmpty() && !term.equals("dumb");
    }
}
