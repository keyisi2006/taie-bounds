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

/** Tai-e entry point. A single TSV is emitted in deterministic source/IR order. */
public final class BoundsAnalysis extends ProgramAnalysis<List<BoundsSolver.Result>> {
    public static final String ID = "bounds";

    public BoundsAnalysis(AnalysisConfig config) { super(config); }

    @Override
    public List<BoundsSolver.Result> analyze() {
        String mode = getOptions().getString("mode").toUpperCase(Locale.ROOT).replace('-', '_');
        var selected = Dimensions.Mode.valueOf(mode);
        var results = new ArrayList<BoundsSolver.Result>();
        var methods = World.get().getClassHierarchy().applicationClasses()
                .flatMap(c -> c.getDeclaredMethods().stream())
                .filter(m -> !m.isAbstract() && !m.isNative())
                .sorted(Comparator.comparing(JMethod::getSignature)).toList();
        for (var method : methods) {
            var ir = method.getIR();
            if (ir.getStmts().stream().noneMatch(s -> Dimensions.access(s) != null)) continue;
            results.addAll(new BoundsSolver(ir, selected).analyze());
        }
        var lines = new ArrayList<String>();
        lines.add("method\tline\tstmt\taccess\tarray\tindex\tstatus\tminIndex\tmaxIndexMinusLength\tdimensions\tnote");
        int safe = 0, unknown = 0;
        for (var r : results) {
            if (r.status().equals("SAFE")) safe++;
            if (r.status().equals("UNKNOWN")) unknown++;
            lines.add(String.join("\t", r.method(), Integer.toString(r.line()), Integer.toString(r.statement()),
                    r.kind(), r.array(), r.index(), r.status(), r.lower(), r.relativeUpper(),
                    Integer.toString(r.dimensions()), r.note()));
        }
        var file = World.get().getOptions().getOutputFile().toPath().toAbsolutePath();
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, lines);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.printf("bounds %s: %d SAFE, %d UNKNOWN, %d UNREACHABLE -> %s%n",
                mode, safe, unknown, results.size() - safe - unknown, file);
        return List.copyOf(results);
    }
}
