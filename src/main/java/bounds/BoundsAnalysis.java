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
import java.util.List;
import java.util.Locale;

import static bounds.BoundsSolver.*;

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
        if (inter) {
            var graph = new CallGraph(methods, entry, options.getBoolean("closed-world"));
            try {
                report = new BoundsSolver(methods, selected, graph, k, limit, options.getBoolean("fields")).solve(null);
            } catch (Budget exhausted) {
                // No incomplete interprocedural fixpoint may be used as a safety proof.
                System.err.println("bounds: " + exhausted.getMessage() + ", reanalyzing all methods independently");
                report = intra(methods, selected, "intra-fallback:" + exhausted.getMessage());
            }
        } else {
            report = intra(methods, selected, null);
        }
        write(report, mode);
        return List.copyOf(report.results());
    }

    private Report intra(List<JMethod> methods, Dimensions.Mode mode, String note) {
        List<Result> results = new ArrayList<>();
        List<Detail> details = new ArrayList<>();
        for (var m : methods) {
            if (m.getIR().getStmts().stream().noneMatch(s -> Dimensions.access(s) != null)) continue;
            var solver = new BoundsSolver(List.of(m), mode, null, 0, 1, getOptions().getBoolean("fields"));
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

    private static String row(Result r) {
        return String.join("\t", r.method(), Integer.toString(r.line()), Integer.toString(r.statement()),
                r.kind(), r.array(), r.index(), r.status(), r.lower(), r.relativeUpper(),
                Integer.toString(r.dimensions()), r.note());
    }

    private void write(Report report, String mode) {
        var lines = new ArrayList<String>();
        lines.add(HEADER);
        int safe = 0, unknown = 0;
        for (var r : report.results()) {
            if (r.status().equals("SAFE")) safe++;
            if (r.status().equals("UNKNOWN")) unknown++;
            lines.add(row(r));
        }
        var file = World.get().getOptions().getOutputFile().toPath().toAbsolutePath();
        String stem = file.getFileName().toString().replaceFirst("\\.tsv$", "");
        var contexts = file.resolveSibling(stem + ".contexts.tsv");
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, lines);
            try (var writer = Files.newBufferedWriter(contexts)) {
                writer.write(HEADER + "\tcontext\n");
                for (var d : report.details()) {
                    writer.write(row(d.result()) + "\t" + d.context() + "\n");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.printf("bounds %s: %d SAFE, %d UNKNOWN, %d UNREACHABLE -> %s%n",
                mode, safe, unknown, report.results().size() - safe - unknown, file);
        System.out.println("Context report: " + contexts);
    }
}
