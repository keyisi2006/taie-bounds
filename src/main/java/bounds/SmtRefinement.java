package bounds;

import org.sosy_lab.common.ShutdownManager;
import org.sosy_lab.common.configuration.Configuration;
import org.sosy_lab.common.configuration.InvalidConfigurationException;
import org.sosy_lab.common.log.LogManager;
import org.sosy_lab.java_smt.SolverContextFactory;
import org.sosy_lab.java_smt.api.SolverContext;
import org.sosy_lab.java_smt.api.SolverException;
import pascal.taie.config.AnalysisOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static bounds.BoundsSolver.*;

/** Stage 3. Only an exhaustive search may discharge an UNKNOWN as SAFE.
 * UNSAFE is a satisfying model for an actual symbolic path, optionally
 * replayed in an isolated child JVM when smt-verify is enabled. */
final class SmtRefinement {
    record Limits(int loops, int depth, int steps, int timeoutMs, boolean verify) {
        Limits(AnalysisOptions opts) {
            this(opts.getInt("smt-loops"), opts.getInt("smt-depth"),
                    opts.getInt("smt-steps"), opts.getInt("smt-timeout-ms"),
                    opts.getBoolean("smt-verify"));
        }
        Limits {
            if (loops < 0 || depth < 0 || steps < 1 || timeoutMs < 1)
                throw new IllegalArgumentException("SMT loop/depth limits must be non-negative, steps/timeout positive");
        }
    }

    record ModelInput(String entry, String inputs, int index, int length, String stack) {}
    record Witness(Detail target, ModelInput model, String verification) {}
    record Outcome(String status, String note, ModelInput model) {
        static Outcome unknown(String reason) { return new Outcome("UNKNOWN", "smt-" + reason, null); }
        static Outcome safe() { return new Outcome("SAFE", "smt-unsat", null); }
        static Outcome unsafe(ModelInput model) { return new Outcome("UNSAFE", "smt-sat", model); }
    }

    private record Site(String method, int statement) {
        Site(Result r) { this(r.method(), r.statement()); }
    }

    private static final class PendingDetail {
        final Detail original;
        Outcome outcome;
        String verification = "SMT_ONLY";

        PendingDetail(Detail original, Outcome outcome) {
            this.original = original;
            this.outcome = outcome;
        }
    }

    private final Limits limits;
    private final SymbolicProgram program;
    private final List<Witness> witnesses = new ArrayList<>();
    private boolean unavailable;

    SmtRefinement(Limits limits, SymbolicProgram program) {
        this.limits = limits;
        this.program = program;
    }

    List<Witness> witnesses() { return List.copyOf(witnesses); }

    Report refine(Report report) { return refine(report, List.of()); }

    Report refine(Report report, List<String> targetClassPath) {
        List<PendingDetail> entries = new ArrayList<>(report.details().size());
        var timer = new ScheduledThreadPoolExecutor(1, task -> {
            Thread t = new Thread(task, "bounds-smt-timeout");
            t.setDaemon(true);
            return t;
        });
        timer.setRemoveOnCancelPolicy(true);
        try {
            for (var detail : report.details()) {
                var result = detail.result();
                if (!result.status().equals("UNKNOWN")) {
                    entries.add(new PendingDetail(detail, null));
                    continue;
                }
                var location = new SymbolicProgram.Location(result.method(), result.statement(), detail.context());
                entries.add(new PendingDetail(detail, solve(location, timer)));
            }
        } finally {
            timer.shutdownNow();
        }

        int verified = 0, skipped = 0;
        if (limits.verify) {
            List<PendingDetail> candidates = entries.stream()
                    .filter(e -> e.outcome != null && e.outcome.model != null).toList();
            if (!candidates.isEmpty()) {
                List<WitnessReplay.Spec> specs = candidates.stream().map(e -> {
                    var r = e.original.result();
                    var m = e.outcome.model;
                    return new WitnessReplay.Spec(r.method(), r.line(), m.entry(), m.inputs(), m.stack());
                }).toList();
                var replayed = WitnessReplay.verify(targetClassPath, specs, limits.timeoutMs);
                for (int i = 0; i < candidates.size(); i++) {
                    var entry = candidates.get(i);
                    var check = replayed.get(i);
                    if (check.mismatch()) {
                        System.err.println("Witness replay mismatch for " + entry.original.result().method()
                                + " L" + entry.original.result().line() + ": " + check.label());
                        entry.outcome = Outcome.unknown("verify-mismatch");
                    } else {
                        entry.verification = check.label();
                        if (check.verified()) verified++;
                        else skipped++;
                    }
                }
            }
        }

        List<Detail> details = new ArrayList<>(entries.size());
        Map<Site, List<Outcome>> bySite = new LinkedHashMap<>();
        for (var entry : entries) {
            if (entry.outcome == null) {
                details.add(entry.original);
                continue;
            }
            var result = entry.original.result();
            bySite.computeIfAbsent(new Site(result), ignored -> new ArrayList<>()).add(entry.outcome);
            var updated = new Detail(update(result, entry.outcome.status, entry.outcome.note),
                    entry.original.context());
            details.add(updated);
            if (entry.outcome.model != null) {
                witnesses.add(new Witness(updated, entry.outcome.model, entry.verification));
            }
        }

        List<Result> results = new ArrayList<>();
        for (Result r : report.results()) {
            var outcomes = bySite.get(new Site(r));
            if (outcomes == null) {
                results.add(r);
                continue;
            }
            // A single counterexample suffices. A proof requires every
            // previously unresolved context to be completely discharged.
            Outcome worst = outcomes.stream().filter(o -> o.model != null).findFirst()
                    .orElseGet(() -> outcomes.stream().filter(o -> o.status.equals("UNKNOWN"))
                            .findFirst().orElseGet(Outcome::safe));
            results.add(update(r, worst.status, worst.note));
        }
        long proofs = bySite.values().stream().flatMap(Collection::stream)
                .filter(o -> o.status.equals("SAFE")).count();
        if (limits.verify) {
            System.out.printf("SMT: %d target sites, %d witnesses (%d verified, %d skipped), %d proven safe contexts%n",
                    bySite.size(), witnesses.size(), verified, skipped, proofs);
        } else {
            System.out.printf("SMT: %d target sites, %d witnesses, %d proven safe contexts%n",
                    bySite.size(), witnesses.size(), proofs);
        }
        return new Report(results, details);
    }

    private static Result update(Result r, String status, String reason) {
        String note = r.note().equals("-") ? reason : r.note() + "+" + reason;
        // Retain the stage-2 bounds as diagnostics even for a symbolic proof.
        return new Result(r.method(), r.line(), r.statement(), r.kind(), r.array(), r.index(),
                status, r.lower(), r.relativeUpper(), r.dimensions(), note);
    }

    /** Finish any in-flight interrupt before closing the solver it belongs to. */
    private static final class Deadline implements AutoCloseable {
        private boolean closed;
        private final ScheduledFuture<?> task;

        Deadline(ScheduledExecutorService timer, ShutdownManager shutdown, int timeoutMs) {
            task = timer.schedule(() -> {
                synchronized (this) {
                    if (!closed) shutdown.requestShutdown("bounds timeout");
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public synchronized void close() {
            closed = true;
            task.cancel(false);
        }
    }

    private Outcome solve(SymbolicProgram.Location location, ScheduledExecutorService timer) {
        if (unavailable) return Outcome.unknown("unavailable");
        if (Thread.currentThread().isInterrupted()) return Outcome.unknown("interrupted");
        var shutdown = ShutdownManager.create();
        // An independent solver per goal keeps cancellation local to that goal.
        try (var context = SolverContextFactory.createSolverContext(Configuration.defaultConfiguration(),
                     LogManager.createNullLogManager(), shutdown.getNotifier(), SolverContextFactory.Solvers.Z3,
                     SmtRefinement::loadNative);
             var prover = context.newProverEnvironment(SolverContext.ProverOptions.GENERATE_MODELS)) {
            Outcome result;
            try (var deadline = new Deadline(timer, shutdown, limits.timeoutMs)) {
                var executor = new SymbolicExecutor(program, program.new Goal(location), limits,
                        context.getFormulaManager(), prover, shutdown.getNotifier());
                result = executor.solve();
            }
            return shutdown.getNotifier().shouldShutdown() ? Outcome.unknown("timeout") : result;
        } catch (SolverException | com.microsoft.z3.Z3Exception e) {
            // Z3 can report cancellation from push/pop as an unchecked exception.
            if (shutdown.getNotifier().shouldShutdown()) return Outcome.unknown("timeout");
            System.err.println("SMT query failed for " + location + ": " + e.getMessage());
            return Outcome.unknown("solver-error");
        } catch (InterruptedException e) {
            if (shutdown.getNotifier().shouldShutdown()) return Outcome.unknown("timeout");
            Thread.currentThread().interrupt();
            return Outcome.unknown("interrupted");
        } catch (InvalidConfigurationException | LinkageError e) {
            unavailable = true;
            System.err.println("Cannot load JavaSMT/Z3. Check -Djava.library.path or smt-native/: " + e);
            return Outcome.unknown("unavailable");
        } finally {
            // JavaSMT may leave the thread interrupted after cancelling a native
            // call. Clear that flag after cleanup only if this goal timed out.
            if (shutdown.getNotifier().shouldShutdown()) Thread.interrupted();
        }
    }

    /** Fall back to the smt-native directory next to the JAR so plain java -jar works. */
    private static void loadNative(String lib) {
        try {
            System.loadLibrary(lib);
            return;
        } catch (UnsatisfiedLinkError first) {
            Path dir = nativeDir();
            if (dir != null) {
                for (String name : List.of(System.mapLibraryName(lib), lib + ".so", lib + ".dylib", lib + ".dll")) {
                    Path candidate = dir.resolve(name);
                    if (Files.isRegularFile(candidate)) {
                        System.load(candidate.toAbsolutePath().toString());
                        return;
                    }
                }
            }
            throw first;
        }
    }

    private static Path nativeDir() {
        try {
            var source = SmtRefinement.class.getProtectionDomain().getCodeSource();
            if (source != null) {
                Path location = Path.of(source.getLocation().toURI()).toAbsolutePath();
                Path base = Files.isDirectory(location) ? location : location.getParent();
                if (base != null) {
                    Path sibling = base.resolve("smt-native");
                    if (Files.isDirectory(sibling)) return sibling;
                }
            }
        } catch (Exception ignored) {
        }
        Path fallback = Path.of("Tai-e", "build", "smt-native").toAbsolutePath();
        return Files.isDirectory(fallback) ? fallback : null;
    }
}
