package bounds;

import pascal.taie.Main;
import pascal.taie.World;
import pascal.taie.language.classes.JMethod;

import java.lang.management.ManagementFactory;
import java.util.*;

/** Measure a fresh solver in a reused Tai-e world. No dataflow facts are reused.
 * The workload includes call-graph construction and in-memory report creation. */
public final class Benchmark {
    public static void main(String[] args) {
        String suite = args[0];
        int warmup = Integer.parseInt(args[3]), samples = Integer.parseInt(args[4]);
        if (warmup < 0 || samples < 1) throw new IllegalArgumentException("Invalid number of iterations");
        Main.buildWorld("-cp", args[1], "--input-classes", args[2], "-a", "bounds");
        var methods = World.get().getClassHierarchy().applicationClasses()
                .flatMap(c -> c.getDeclaredMethods().stream())
                .filter(m -> !m.isAbstract() && !m.isNative())
                .sorted(Comparator.comparing(JMethod::getSignature)).toList();
        var bean = ManagementFactory.getThreadMXBean();
        var allocator = bean instanceof com.sun.management.ThreadMXBean b && b.isThreadAllocatedMemoryEnabled()
                ? b : null;
        long[] elapsed = new long[samples];
        long[] allocated = new long[samples];
        BoundsSolver.Report baseline = null;
        for (int i = -warmup; i < samples; i++) {
            long initial = allocator == null ? 0 : allocator.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            var graph = new CallGraph(methods, "auto", false);
            var solver = new BoundsSolver(methods, Dimensions.Mode.FULL, graph, 3, 4096, true);
            var report = solver.solve(null);
            long duration = System.nanoTime() - start;
            if (i >= 0) {
                elapsed[i] = duration;
                allocated[i] = allocator == null ? -1 : allocator.getCurrentThreadAllocatedBytes() - initial;
            }
            if (baseline == null) baseline = report;
            else if (!baseline.equals(report)) throw new AssertionError("Inconsistent repeated analysis of " + suite);
        }
        Arrays.sort(elapsed);
        Arrays.sort(allocated);
        var results = baseline.results();
        var details = baseline.details();
        String memory = allocator == null ? "n/a" : String.format(Locale.ROOT, "%.2f",
                allocated[samples / 2] / 1048576.0);
        System.out.printf(Locale.ROOT, "BENCH %s warmup=%d samples=%d median_ms=%.3f p90_ms=%.3f "
                        + "allocated_MiB=%s safe=%d/%d safe_contexts=%d/%d%n",
                suite, warmup, samples, elapsed[samples / 2] / 1e6,
                elapsed[(int) Math.ceil(samples * 0.9) - 1] / 1e6, memory,
                results.stream().filter(r -> r.status().equals("SAFE")).count(), results.size(),
                details.stream().filter(r -> r.result().status().equals("SAFE")).count(), details.size());
    }
}
