package bounds;

import pascal.taie.World;
import pascal.taie.analysis.ProgramAnalysis;
import pascal.taie.config.AnalysisConfig;
import pascal.taie.language.classes.JMethod;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import static bounds.BoundsSolver.*;
import static bounds.SmtRefinement.Witness;

/** Tai-e entry point. Aggregate by access, with a companion TSV for individual contexts. */
public final class BoundsAnalysis extends ProgramAnalysis<List<BoundsSolver.Result>> {
    public static final String ID = "bounds";
    private static final String HEADER = "method\tline\tstmt\taccess\tarray\tindex\tstatus"
            + "\tminIndex\tmaxIndexMinusLength\tdimensions\tnote";

    public BoundsAnalysis(AnalysisConfig config) { super(config); }

    @Override
    public List<Result> analyze() {
        var options = getOptions();
        String mode = options.getString("mode").toUpperCase(Locale.ROOT).replace('-', '_');
        var selected = Dimensions.Mode.valueOf(mode);
        boolean inter = options.getBoolean("inter");
        int k = options.getInt("k"), limit = options.getInt("max-contexts");
        String entry = options.getString("entry");
        if (k < 0 || limit <= 0) throw new IllegalArgumentException("Expected k >= 0 and max-contexts > 0");
        var methods = World.get().getClassHierarchy().applicationClasses()
                .flatMap(c -> c.getDeclaredMethods().stream())
                .filter(m -> !m.isAbstract() && !m.isNative())
                .sorted(Comparator.comparing(JMethod::getSignature)).toList();
        Report report;
        List<Witness> witnesses = List.of();
        if (inter) {
            var graph = new CallGraph(methods, entry, options.getBoolean("closed-world"));
            try {
                var solver = new BoundsSolver(methods, selected, graph, k, limit, options.getBoolean("fields"),
                        options.getBoolean("compiler-classpath"));
                report = solver.solve(null);
                if (options.getBoolean("smt") && report.results().stream().anyMatch(r -> r.status().equals("UNKNOWN"))) {
                    var program = new SymbolicProgram(solver.instances(), methods, k);
                    var smt = new SmtRefinement(new SmtRefinement.Limits(options), program);
                    report = smt.refine(report, targetClassPath());
                    witnesses = smt.witnesses();
                }
            } catch (Budget exhausted) {
                // No incomplete interprocedural fixpoint may be used as a safety proof.
                System.err.println("bounds: " + exhausted.getMessage() + ", reanalyzing all methods independently");
                report = intra(methods, selected, "intra-fallback:" + exhausted.getMessage());
            }
        } else {
            report = intra(methods, selected, null);
        }
        write(report, mode, witnesses);
        return List.copyOf(report.results());
    }

    private Report intra(List<JMethod> methods, Dimensions.Mode mode, String note) {
        List<Result> results = new ArrayList<>();
        List<Detail> details = new ArrayList<>();
        for (var m : methods) {
            if (m.getIR().getStmts().stream().noneMatch(s -> Dimensions.access(s) != null)) continue;
            var solver = new BoundsSolver(List.of(m), mode, null, 0, 1, getOptions().getBoolean("fields"),
                    getOptions().getBoolean("compiler-classpath"));
            Report local;
            try {
                local = solver.solve(note);
            } catch (Budget exhausted) {
                local = solver.report(exhausted.getMessage(), true);
            }
            results.addAll(local.results());
            details.addAll(local.details());
        }
        return new Report(results, details);
    }

    private static List<String> targetClassPath() {
        var opts = World.get().getOptions();
        var entries = new LinkedHashSet<String>();
        if (opts.getAppClassPath() != null) entries.addAll(opts.getAppClassPath());
        if (opts.getClassPath() != null) entries.addAll(opts.getClassPath());
        return List.copyOf(entries);
    }

    private static String row(Result r) {
        return String.join("\t", r.method(), Integer.toString(r.line()), Integer.toString(r.statement()),
                r.kind(), r.array(), r.index(), r.status(), r.lower(), r.relativeUpper(),
                Integer.toString(r.dimensions()), r.note());
    }

    private static String witnessRow(Witness witness) {
        var target = witness.target();
        var r = target.result();
        var model = witness.model();
        return String.join("\t", r.method(), Integer.toString(r.line()), Integer.toString(r.statement()),
                r.kind(), target.context(), model.entry(), model.inputs(), Integer.toString(model.index()),
                Integer.toString(model.length()), model.stack(), witness.verification());
    }

    private void write(Report report, String mode, List<Witness> witnesses) {
        var lines = new ArrayList<String>();
        lines.add(HEADER);
        int safe = 0, unsafe = 0, unknown = 0, unreachable = 0, notCovered = 0;
        for (var r : report.results()) {
            if (r.status().equals("SAFE")) safe++;
            if (r.status().equals("UNKNOWN")) unknown++;
            if (r.status().equals("UNREACHABLE")) unreachable++;
            if (r.status().equals("NOT_COVERED")) notCovered++;
            if (r.status().equals("UNSAFE")) unsafe++;
            lines.add(row(r));
        }
        var file = World.get().getOptions().getOutputFile().toPath().toAbsolutePath();
        String stem = file.getFileName().toString().replaceFirst("\\.tsv$", "");
        var contexts = file.resolveSibling(stem + ".contexts.tsv");
        var models = file.resolveSibling(stem + ".witnesses.tsv");
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, lines);
            try (var writer = Files.newBufferedWriter(contexts)) {
                writer.write(HEADER + "\tcontext\n");
                for (var d : report.details()) {
                    writer.write(row(d.result()) + "\t" + d.context() + "\n");
                }
            }
            // Always replace the sidecar so a rerun cannot expose stale inputs.
            try (var writer = Files.newBufferedWriter(models)) {
                writer.write("method\tline\tstmt\taccess\tcontext\tentry\tinputs\tindex\tlength\tstack\tverification\n");
                for (var w : witnesses) {
                    writer.write(witnessRow(w));
                    writer.newLine();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.printf("bounds %s: %d SAFE, %d UNSAFE, %d UNKNOWN, %d UNREACHABLE, %d NOT_COVERED -> %s%n",
                mode, safe, unsafe, unknown, unreachable, notCovered, file);
        System.out.println("Witness report: " + models);
        System.out.println("Context report: " + contexts);
    }
}
