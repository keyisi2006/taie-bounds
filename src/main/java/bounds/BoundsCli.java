package bounds;

import pascal.taie.Main;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Single user-facing CLI entry point (invoked via ./jbounds).
 * Accepts .java files, source directories, or compiled .class/.jar paths,
 * compiles sources automatically with -g, suppresses Tai-e's verbose startup
 * logs unless --verbose is passed, and renders terminal / HTML reports.
 */
public final class BoundsCli {
    private BoundsCli() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help")) {
            printHelp();
            return;
        }
        if (args[0].equals("view")) {
            ReportRenderer.main(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        if (args[0].equals("verify")) {
            WitnessReplay.main(Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        int status;
        try {
            status = runAnalyze(args);
        } catch (IllegalArgumentException e) {
            System.err.println("jbounds: " + e.getMessage());
            status = 2;
        }
        if (status != 0) System.exit(status);
    }

    private static int runAnalyze(String[] args) throws Exception {
        List<Path> inputs = new ArrayList<>();
        List<Path> sourceDirs = new ArrayList<>();
        List<String> extraCp = new ArrayList<>();
        String mainClass = null;
        String inputClasses = null;
        List<String> entries = new ArrayList<>();
        String mode = "full";
        boolean inter = true;
        boolean fields = true;
        boolean closedWorld = false;
        int k = 3;
        int maxContexts = 4096;
        boolean smt = true;
        int smtLoops = 64;
        int smtDepth = 12;
        int smtSteps = 20000;
        int smtTimeoutMs = 3000;
        boolean verify = false;
        Path htmlOut = null;
        Path tsvOut = null;
        String title = null;
        boolean terminal = true;
        boolean showAll = false;
        boolean verbose = false;
        boolean failOnUnsafe = false;
        String colorMode = "auto";

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "-h", "--help" -> { printHelp(); return 0; }
                case "-m", "--main" -> mainClass = requireArg(args, ++i, arg);
                case "-e", "--entry" -> {
                    String value = requireArg(args, ++i, arg).strip();
                    if (value.isEmpty() || value.contains(";") || value.lines().count() > 1) {
                        System.err.println("jbounds: expected a non-empty --entry value");
                        return 2;
                    }
                    entries.add(value);
                }
                case "--classes" -> inputClasses = requireArg(args, ++i, arg);
                case "-o", "--html" -> htmlOut = Path.of(requireArg(args, ++i, arg));
                case "--tsv" -> tsvOut = Path.of(requireArg(args, ++i, arg));
                case "--sources" -> addPaths(requireArg(args, ++i, arg), sourceDirs);
                case "--cp" -> addStrings(requireArg(args, ++i, arg), extraCp);
                case "--verify" -> verify = true;
                case "--no-smt" -> smt = false;
                case "--no-inter" -> inter = false;
                case "--no-fields" -> fields = false;
                case "--closed-world" -> closedWorld = true;
                case "-k" -> k = Integer.parseInt(requireArg(args, ++i, arg));
                case "--mode" -> mode = requireArg(args, ++i, arg);
                case "--max-contexts" -> maxContexts = Integer.parseInt(requireArg(args, ++i, arg));
                case "--smt-loops" -> smtLoops = Integer.parseInt(requireArg(args, ++i, arg));
                case "--smt-depth" -> smtDepth = Integer.parseInt(requireArg(args, ++i, arg));
                case "--smt-steps" -> smtSteps = Integer.parseInt(requireArg(args, ++i, arg));
                case "--smt-timeout" -> smtTimeoutMs = Integer.parseInt(requireArg(args, ++i, arg));
                case "--title" -> title = requireArg(args, ++i, arg);
                case "--all" -> showAll = true;
                case "--no-terminal" -> terminal = false;
                case "--color" -> colorMode = requireArg(args, ++i, arg);
                case "-v", "--verbose" -> verbose = true;
                case "--fail-on-unsafe" -> failOnUnsafe = true;
                default -> {
                    if (arg.startsWith("-")) {
                        System.err.println("jbounds: unknown option '" + arg + "' (try --help)");
                        return 2;
                    }
                    inputs.add(Path.of(arg));
                }
            }
        }
        if (inputs.isEmpty()) {
            System.err.println("jbounds: no input files or directories given (try --help)");
            return 2;
        }

        List<Path> javaFiles = new ArrayList<>();
        List<String> classDirs = new ArrayList<>();
        Set<Path> discoveredSourceDirs = new LinkedHashSet<>();

        for (Path input : inputs) {
            if (!Files.exists(input)) {
                System.err.println("jbounds: path not found: " + input);
                return 2;
            }
            if (Files.isDirectory(input)) {
                List<Path> found = findJavaFiles(input);
                if (!found.isEmpty()) {
                    javaFiles.addAll(found);
                    discoveredSourceDirs.add(input.toAbsolutePath().normalize());
                } else {
                    classDirs.add(input.toAbsolutePath().normalize().toString());
                }
            } else {
                String name = input.getFileName().toString();
                if (name.endsWith(".java")) {
                    javaFiles.add(input.toAbsolutePath().normalize());
                    Path parent = input.toAbsolutePath().normalize().getParent();
                    if (parent != null) discoveredSourceDirs.add(parent);
                } else if (name.endsWith(".jar") || name.endsWith(".zip")) {
                    classDirs.add(input.toAbsolutePath().normalize().toString());
                } else {
                    System.err.println("jbounds: unsupported input file: " + input
                            + " (expected .java, .jar, or directory)");
                    return 2;
                }
            }
        }
        discoveredSourceDirs.addAll(sourceDirs);

        Path tempRoot = Files.createTempDirectory("jbounds-");
        try {
            if (!javaFiles.isEmpty()) {
                Path compiledDir = tempRoot.resolve("classes");
                Files.createDirectories(compiledDir);
                int rc = compileJava(javaFiles, compiledDir, extraCp, verbose);
                if (rc != 0) return rc;
                classDirs.add(0, compiledDir.toString());
            }
            if (classDirs.isEmpty()) {
                System.err.println("jbounds: nothing to analyze");
                return 2;
            }

            Path effectiveTsv = tsvOut != null ? tsvOut.toAbsolutePath() : tempRoot.resolve("bounds.tsv");
            if (effectiveTsv.getParent() != null) Files.createDirectories(effectiveTsv.getParent());

            String boundsOpt = String.join(";",
                    "mode:" + mode,
                    "inter:" + inter,
                    "fields:" + fields,
                    "compiler-classpath:" + (!javaFiles.isEmpty() && classDirs.size() == 1 && extraCp.isEmpty()),
                    "k:" + k,
                    "closed-world:" + closedWorld,
                    "entry:" + (entries.isEmpty() ? "auto" : String.join(",", entries)),
                    "max-contexts:" + maxContexts,
                    "smt:" + smt,
                    "smt-loops:" + smtLoops,
                    "smt-depth:" + smtDepth,
                    "smt-steps:" + smtSteps,
                    "smt-timeout-ms:" + smtTimeoutMs,
                    "smt-verify:" + verify);

            List<String> taieArgs = new ArrayList<>();
            if (inputClasses != null) {
                for (String cp : classDirs) {
                    taieArgs.add("-cp");
                    taieArgs.add(cp);
                }
                taieArgs.add("--input-classes");
                taieArgs.add(inputClasses);
            } else {
                for (String acp : classDirs) {
                    taieArgs.add("-acp");
                    taieArgs.add(acp);
                }
            }
            for (String cp : extraCp) {
                taieArgs.add("-cp");
                taieArgs.add(cp);
            }
            if (mainClass != null) {
                taieArgs.add("-m");
                taieArgs.add(mainClass);
            }
            taieArgs.add("-a");
            taieArgs.add("bounds=" + boundsOpt);
            taieArgs.add("--output-dir");
            taieArgs.add(tempRoot.resolve("taie-out").toString());
            taieArgs.add("--output");
            taieArgs.add(effectiveTsv.toString());

            if (!runTaie(taieArgs.toArray(String[]::new), verbose)) return 1;

            String reportTitle = title != null ? title : inferTitle(inputs, mainClass, inputClasses);
            ReportModel model = ReportModel.load(reportTitle, Map.of(reportTitle, effectiveTsv),
                    new ArrayList<>(discoveredSourceDirs));
            if (htmlOut != null) {
                HtmlReport.write(model, htmlOut);
            }
            if (terminal) {
                boolean useColor = resolveColor(colorMode);
                new TerminalReport(System.out, useColor, showAll).render(model, htmlOut);
            } else if (htmlOut != null) {
                System.out.println("HTML report: " + htmlOut);
            }
            return failOnUnsafe && model.stats.unsafe() > 0 ? 1 : 0;
        } finally {
            deleteRecursively(tempRoot);
        }
    }

    private static int compileJava(List<Path> files, Path outDir, List<String> extraCp, boolean verbose) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            System.err.println("jbounds: javac unavailable (JDK 17 required to compile .java inputs)");
            return 2;
        }
        List<String> opts = new ArrayList<>();
        opts.add("--release");
        opts.add("17");
        opts.add("-encoding");
        opts.add("UTF-8");
        opts.add("-g");
        opts.add("-d");
        opts.add(outDir.toString());
        if (!extraCp.isEmpty()) {
            opts.add("-cp");
            opts.add(String.join(File.pathSeparator, extraCp));
        }
        for (Path f : files) opts.add(f.toString());

        var outBuf = new ByteArrayOutputStream();
        var errBuf = new ByteArrayOutputStream();
        int rc = compiler.run(null, outBuf, errBuf, opts.toArray(String[]::new));
        String errText = errBuf.toString(StandardCharsets.UTF_8);
        if (rc != 0) {
            System.err.println("jbounds: javac failed:");
            if (!errText.isEmpty()) System.err.print(errText);
            return 1;
        }
        if (verbose && !errText.isEmpty()) System.err.print(errText);
        return 0;
    }

    private static boolean runTaie(String[] taieArgs, boolean verbose) {
        if (verbose) {
            Main.main(taieArgs);
            return true;
        }
        PrintStream realOut = System.out;
        var captured = new ByteArrayOutputStream();
        try (var silent = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setOut(silent);
            Main.main(taieArgs);
            return true;
        } catch (Throwable t) {
            System.setOut(realOut);
            String log = captured.toString(StandardCharsets.UTF_8);
            if (!log.isBlank()) System.err.print(log);
            System.err.println("jbounds: analysis failed: " + t.getMessage());
            return false;
        } finally {
            System.setOut(realOut);
        }
    }

    private static List<Path> findJavaFiles(Path dir) throws IOException {
        try (var stream = Files.walk(dir)) {
            return stream.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".java"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .sorted().toList();
        }
    }

    private static String inferTitle(List<Path> inputs, String mainClass, String inputClasses) {
        if (mainClass != null) return mainClass;
        if (inputClasses != null && !inputClasses.contains(",")) return inputClasses;
        if (inputs.size() == 1) {
            String name = inputs.get(0).getFileName().toString();
            return name.replaceFirst("\\.java$", "");
        }
        return inputs.stream().map(p -> p.getFileName().toString().replaceFirst("\\.java$", ""))
                .limit(3).reduce((a, b) -> a + ", " + b).orElse("Analysis");
    }

    private static void addPaths(String raw, List<Path> dest) {
        for (String part : raw.split("[" + File.pathSeparator + ",]")) {
            if (!part.isBlank()) dest.add(Path.of(part.trim()));
        }
    }

    private static void addStrings(String raw, List<String> dest) {
        for (String part : raw.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!part.isBlank()) dest.add(part.trim());
        }
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) throw new IllegalArgumentException("missing value for " + flag);
        return args[idx];
    }

    private static boolean resolveColor(String mode) {
        if (mode.equals("always")) return true;
        if (mode.equals("never")) return false;
        if (System.getenv("NO_COLOR") != null) return false;
        if (System.console() != null) return true;
        String term = System.getenv("TERM");
        return term != null && !term.isEmpty() && !term.equals("dumb");
    }

    private static void deleteRecursively(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {
        }
    }

    private static void printHelp() {
        System.out.println("""
                jbounds — Three-stage Java array bounds checker (Points-to + Octagon + BV32 SMT)

                Usage:
                  jbounds <files-or-dirs...> [options]     Analyze .java sources, .class dirs, or .jar files
                  jbounds view <report.tsv> [options]      Render existing TSV report(s) to terminal / HTML
                  jbounds verify <cp> <witnesses.tsv>      Replay witnesses in an isolated child JVM

                Examples:
                  jbounds source/                          Compile source/**/*.java, auto-detect main, print report
                  jbounds source/ -m Main --verify -o report.html
                  jbounds examples/BoundsDesign.java --verify
                  jbounds build/app --sources source -m com.example.Main

                Analysis options:
                  -m, --main <Class>       Main entry class (e.g. Main or pkg.Main)
                  -e, --entry <spec>       auto (default), all, or Class.method[,Class.method...]
                                           Repeat -e to combine explicit entries (all overloads)
                  --classes <C1,C2,...>    Analyze only specific classes from the given classpath
                  --cp <classpath>         Additional dependency classpath for compilation & analysis
                  --sources <dirs>         Source directories for snippets when analyzing compiled classes
                  --verify                 Replay SMT witnesses in an isolated child JVM
                  --no-smt                 Disable Stage 3 SMT refinement (abstract interpretation only)
                  -k <n>                   Call-site context depth (default: 3)
                  --mode <name>            Stage 2 domain: full (default), no-stride, scales, octagon, interval
                  --no-inter               Intraprocedural mode only
                  --no-fields              Disable mutable field numeric tracking
                  --closed-world           Assume loaded classes form a closed class hierarchy
                  --max-contexts <n>       Interprocedural context budget (default: 4096)
                  --smt-loops <n>          Loop back-edge limit per invocation (default: 64)
                  --smt-depth <n>          Symbolic call depth limit (default: 12)
                  --smt-steps <n>          Symbolic step budget per target (default: 20000)
                  --smt-timeout <ms>       Z3 solver timeout per target in ms (default: 3000)

                Output options:
                  -o, --html <file>        Write single-file interactive HTML report
                  --tsv <file>             Keep raw TSV triplet (.tsv, .contexts.tsv, .witnesses.tsv)
                  --title <text>           Custom report title
                  --all                    Also list SAFE, UNREACHABLE and NOT_COVERED accesses
                  --no-terminal            Skip terminal summary (useful with -o / --tsv)
                  --color <mode>           ANSI color: auto (default), always, never
                  --fail-on-unsafe         Exit with status 1 if any UNSAFE access is found
                  -v, --verbose            Show full javac and Tai-e internal logs
                  -h, --help               Show this help message""");
    }
}
