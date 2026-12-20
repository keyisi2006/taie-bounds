package bounds;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.lang.reflect.*;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Isolated JVM replay for SMT witnesses. Runs in a short-lived child JVM with
 * a fresh classloader per witness so static fields and class initializers start
 * clean, and untrusted target code cannot affect the analyzer process.
 */
public final class WitnessReplay {
    static final int MAX_ARRAY_LENGTH = 16_000_000;
    private static final String PREFIX = "REPLAY\t";
    private static final ObjectMapper JSON = new ObjectMapper();

    record Spec(String targetMethod, int line, String entry, String inputs, String stack) {}

    record Outcome(Kind kind, String label) {
        enum Kind { VERIFIED, SKIPPED, MISMATCH }
        boolean verified() { return kind == Kind.VERIFIED; }
        boolean mismatch() { return kind == Kind.MISMATCH; }
    }

    private record Signature(String className, String methodName, List<String> paramTypes) {
        static Signature parse(String sig) {
            if (!sig.startsWith("<") || !sig.endsWith(">"))
                throw new IllegalArgumentException("Malformed signature: " + sig);
            String body = sig.substring(1, sig.length() - 1);
            int colon = body.indexOf(": ");
            String cls = body.substring(0, colon);
            String sub = body.substring(colon + 2);
            int open = sub.indexOf('('), close = sub.lastIndexOf(')');
            int space = sub.lastIndexOf(' ', open);
            String name = sub.substring(space + 1, open);
            String raw = sub.substring(open + 1, close).trim();
            List<String> params = raw.isEmpty() ? List.of() : Arrays.asList(raw.split(","));
            return new Signature(cls, name, params);
        }
    }

    private record FrameExpectation(String className, String methodName, int line) {
        static FrameExpectation parse(String text) {
            int colon = text.indexOf(':');
            String head = colon < 0 ? text : text.substring(0, colon);
            int dot = head.lastIndexOf('.');
            String cls = head.substring(0, dot);
            String method = head.substring(dot + 1);
            int line = -1;
            if (colon >= 0) {
                int at = text.indexOf('@', colon);
                String num = at < 0 ? text.substring(colon + 1) : text.substring(colon + 1, at);
                if (!num.isEmpty()) line = Integer.parseInt(num);
            }
            return new FrameExpectation(cls, method, line);
        }
    }

    private static final class Skip extends RuntimeException {
        Skip(String reason) { super(reason); }
    }

    private WitnessReplay() {}

    static List<Outcome> verify(List<String> targetClassPath, List<Spec> specs, int timeoutMs) {
        if (specs.isEmpty()) return List.of();
        if (targetClassPath == null || targetClassPath.isEmpty()) {
            return Collections.nCopies(specs.size(), new Outcome(Outcome.Kind.SKIPPED, "SKIPPED:no-classpath"));
        }
        String joined = String.join(File.pathSeparator, targetClassPath);
        List<Outcome> outcomes = new ArrayList<>(specs.size());
        long perWitnessMs = Math.max(timeoutMs, 2000L);
        try (var worker = new Worker(joined)) {
            for (Spec spec : specs) {
                outcomes.add(worker.run(spec, perWitnessMs));
            }
        }
        return outcomes;
    }

    private static final class Worker implements AutoCloseable {
        private final String targetCp;
        private final ExecutorService readerPool = Executors.newSingleThreadExecutor(task -> {
            Thread t = new Thread(task, "bounds-replay-reader");
            t.setDaemon(true);
            return t;
        });
        private Process process;
        private BufferedWriter in;
        private BufferedReader out;

        Worker(String targetCp) { this.targetCp = targetCp; }

        Outcome run(Spec spec, long timeoutMs) {
            if (spec.line <= 0) return new Outcome(Outcome.Kind.SKIPPED, "SKIPPED:no-line-info");
            Future<String> future = null;
            try {
                ensureStarted();
                in.write(String.join("\t", sanitize(spec.targetMethod), Integer.toString(spec.line),
                        sanitize(spec.entry), sanitize(spec.inputs), sanitize(spec.stack)));
                in.newLine();
                in.flush();
                final BufferedReader reader = out;
                future = readerPool.submit(() -> {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.startsWith(PREFIX)) return line.substring(PREFIX.length());
                    }
                    return null;
                });
                String response = future.get(timeoutMs, TimeUnit.MILLISECONDS);
                if (response == null) {
                    reset();
                    return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:worker-exit");
                }
                return parseOutcome(response);
            } catch (TimeoutException e) {
                if (future != null) future.cancel(true);
                reset();
                return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:timeout");
            } catch (Exception e) {
                reset();
                return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:error(" + sanitize(e.getClass().getSimpleName()) + ")");
            }
        }

        private void ensureStarted() throws IOException {
            if (process != null && process.isAlive()) return;
            reset();
            String javaBin = Path.of(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java")
                    .toString();
            String selfCp = selfClassPath();
            var builder = new ProcessBuilder(javaBin, "-Xmx512m", "-cp", selfCp,
                    WitnessReplay.class.getName(), "--worker", targetCp);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            in = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        }

        private void reset() {
            // Closing a BufferedReader may wait on the lock held by readLine.
            // Terminate its process first to unblock the outstanding read.
            if (process != null) {
                process.destroyForcibly();
                try { process.waitFor(1, TimeUnit.SECONDS); } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (in != null) try { in.close(); } catch (IOException ignored) {}
            if (out != null) try { out.close(); } catch (IOException ignored) {}
            in = null;
            out = null;
            process = null;
        }

        @Override
        public void close() {
            reset();
            readerPool.shutdownNow();
        }
    }

    private static String selfClassPath() {
        String cp = System.getProperty("java.class.path");
        if (cp != null && !cp.isEmpty()) return cp;
        try {
            return Path.of(WitnessReplay.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot determine replay classpath", e);
        }
    }

    private static Outcome parseOutcome(String label) {
        if (label.equals("VERIFIED")) return new Outcome(Outcome.Kind.VERIFIED, label);
        if (label.startsWith("SKIPPED:")) return new Outcome(Outcome.Kind.SKIPPED, label);
        return new Outcome(Outcome.Kind.MISMATCH, label);
    }

    private static String sanitize(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ');
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--worker")) {
            runWorker(args[1]);
            return;
        }
        if (args.length == 2) {
            verifyFile(args[0], Path.of(args[1]));
            return;
        }
        System.err.println("Usage: bounds.WitnessReplay <target-classpath> <witnesses.tsv>");
        System.exit(2);
    }

    private static void verifyFile(String targetCp, Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<Spec> specs = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) continue;
            String[] cols = line.split("\t", -1);
            if (cols.length < 10) continue;
            specs.add(new Spec(cols[0], Integer.parseInt(cols[1]), cols[5], cols[6], cols[9]));
        }
        List<String> entries = Arrays.stream(targetCp.split(java.util.regex.Pattern.quote(File.pathSeparator)))
                .filter(s -> !s.isEmpty()).toList();
        List<Outcome> outcomes = verify(entries, specs, 3000);
        int verified = 0, skipped = 0, mismatch = 0;
        for (int i = 0; i < specs.size(); i++) {
            Outcome o = outcomes.get(i);
            if (o.verified()) verified++;
            else if (o.mismatch()) {
                mismatch++;
                System.err.println("MISMATCH: " + specs.get(i).targetMethod + " L" + specs.get(i).line
                        + " -> " + o.label);
            } else skipped++;
        }
        System.out.printf("Replay %s: %d verified, %d skipped, %d mismatch (of %d)%n",
                file.getFileName(), verified, skipped, mismatch, specs.size());
        if (mismatch > 0) System.exit(1);
    }

    private static void runWorker(String targetCp) throws Exception {
        PrintStream protocol = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream(), false, StandardCharsets.UTF_8));
        URL[] urls = parseUrls(targetCp);
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String[] cols = line.split("\t", -1);
            Outcome outcome;
            if (cols.length < 5) {
                outcome = new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:malformed-request");
            } else {
                var spec = new Spec(cols[0], Integer.parseInt(cols[1]), cols[2], cols[3], cols[4]);
                outcome = replayIsolated(urls, spec);
            }
            protocol.println(PREFIX + outcome.label);
            protocol.flush();
        }
    }

    private static URL[] parseUrls(String targetCp) throws Exception {
        String[] parts = targetCp.split(java.util.regex.Pattern.quote(File.pathSeparator));
        List<URL> urls = new ArrayList<>();
        for (String part : parts) {
            if (!part.isEmpty()) urls.add(Path.of(part).toAbsolutePath().toUri().toURL());
        }
        return urls.toArray(URL[]::new);
    }

    private static Outcome replayIsolated(URL[] urls, Spec spec) {
        // Platform classloader exposes JDK modules without the parent app classpath,
        // guaranteeing fresh classes and fresh <clinit> execution for every witness.
        try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            return replayOne(loader, spec);
        } catch (Skip s) {
            return new Outcome(Outcome.Kind.SKIPPED, "SKIPPED:" + sanitize(s.getMessage()));
        } catch (OutOfMemoryError e) {
            return new Outcome(Outcome.Kind.SKIPPED, "SKIPPED:oom");
        } catch (Throwable t) {
            return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:setup(" + sanitize(t.getClass().getSimpleName()) + ")");
        }
    }

    private static Outcome replayOne(ClassLoader loader, Spec spec) throws Exception {
        Signature entry = Signature.parse(spec.entry);
        Signature target = Signature.parse(spec.targetMethod);
        JsonNode root = JSON.readTree(spec.inputs);
        Map<String, Object> env = new HashMap<>();

        Class<?> entryClass = Class.forName(entry.className, false, loader);
        Class<?>[] paramTypes = new Class<?>[entry.paramTypes.size()];
        for (int i = 0; i < paramTypes.length; i++) {
            paramTypes[i] = resolveType(loader, entry.paramTypes.get(i));
        }

        Object receiver = null;
        if (!entry.methodName.equals("<init>") && !entry.methodName.equals("<clinit>") && root.has("this")) {
            receiver = buildValue(loader, root.get("this"), entryClass, "this", env);
        }
        JsonNode argsNode = root.get("args");
        Object[] args = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            args[i] = buildValue(loader, argsNode.get(i), paramTypes[i], "args[" + i + "]", env);
        }

        Throwable thrown = null;
        try {
            if (entry.methodName.equals("<clinit>")) {
                Class.forName(entry.className, true, loader);
            } else if (entry.methodName.equals("<init>")) {
                Constructor<?> ctor = entryClass.getDeclaredConstructor(paramTypes);
                ctor.setAccessible(true);
                ctor.newInstance(args);
            } else {
                Method method = findMethod(entryClass, entry.methodName, paramTypes);
                method.setAccessible(true);
                method.invoke(Modifier.isStatic(method.getModifiers()) ? null : receiver, args);
            }
        } catch (InvocationTargetException e) {
            thrown = e.getTargetException();
        } catch (ExceptionInInitializerError e) {
            thrown = e.getCause() != null ? e.getCause() : e;
        }
        if (thrown instanceof ExceptionInInitializerError e && e.getCause() != null) {
            thrown = e.getCause();
        }
        if (thrown == null) return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:no-exception");
        if (!(thrown instanceof ArrayIndexOutOfBoundsException)) {
            return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:exception(" + thrown.getClass().getSimpleName() + ")");
        }
        return checkStack(thrown.getStackTrace(), target, spec.line, spec.stack);
    }

    private static Outcome checkStack(StackTraceElement[] trace, Signature target, int targetLine, String stackText) {
        if (trace.length == 0) return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:empty-stack");
        StackTraceElement top = trace[0];
        if (!matches(top, target.className, target.methodName, targetLine)) {
            return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:site("
                    + top.getClassName() + "." + top.getMethodName() + ":" + top.getLineNumber() + ")");
        }
        if (stackText != null && !stackText.isEmpty()) {
            String[] parts = stackText.split(" -> ");
            if (trace.length < parts.length) {
                return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:short-stack");
            }
            for (int i = 0; i < parts.length; i++) {
                FrameExpectation expected = FrameExpectation.parse(parts[parts.length - 1 - i]);
                if (!matches(trace[i], expected.className, expected.methodName, expected.line)) {
                    return new Outcome(Outcome.Kind.MISMATCH, "MISMATCH:frame" + i + "("
                            + trace[i].getClassName() + "." + trace[i].getMethodName()
                            + ":" + trace[i].getLineNumber() + ")");
                }
            }
        }
        return new Outcome(Outcome.Kind.VERIFIED, "VERIFIED");
    }

    private static boolean matches(StackTraceElement actual, String cls, String method, int line) {
        if (!actual.getClassName().equals(cls) || !actual.getMethodName().equals(method)) return false;
        if (line <= 0 || actual.getLineNumber() <= 0) throw new Skip("no-line-info");
        return actual.getLineNumber() == line;
    }

    private static Object buildValue(ClassLoader loader, JsonNode node, Class<?> expected,
                                     String path, Map<String, Object> env) throws Exception {
        if (node == null || node.isNull()) return null;
        if (node.isIntegralNumber() || node.isBoolean()) return convertPrimitive(node, expected);
        if (node.isArray()) {
            int length = node.size();
            if (length > MAX_ARRAY_LENGTH) throw new Skip("large-array");
            Class<?> component = expected.isArray() ? expected.getComponentType() : int.class;
            Object array = Array.newInstance(component, length);
            for (int i = 0; i < length; i++) {
                Array.set(array, i, buildValue(loader, node.get(i), component, path + "[" + i + "]", env));
            }
            env.put(path, array);
            return array;
        }
        if (node.isObject()) {
            if (node.has("alias")) {
                String key = node.get("alias").asText();
                if (!env.containsKey(key)) throw new IllegalStateException("Unknown alias: " + key);
                return env.get(key);
            }
            if (node.has("length")) {
                int length = node.get("length").asInt();
                if (length < 0 || length > MAX_ARRAY_LENGTH) throw new Skip("large-array");
                Class<?> component = expected.isArray() ? expected.getComponentType() : int.class;
                Object array = Array.newInstance(component, length);
                JsonNode def = node.get("default");
                if (def != null && !def.isNull() && def.asInt() != 0) {
                    Object fill = convertPrimitive(def, component);
                    for (int i = 0; i < length; i++) Array.set(array, i, fill);
                }
                JsonNode elements = node.get("elements");
                if (elements != null && elements.isObject()) {
                    var fields = elements.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        int index = Integer.parseInt(entry.getKey());
                        Array.set(array, index, buildValue(loader, entry.getValue(), component,
                                path + "[" + index + "]", env));
                    }
                }
                env.put(path, array);
                return array;
            }
            if (node.has("new")) {
                Signature sig = Signature.parse(node.get("new").asText());
                Class<?> cls = Class.forName(sig.className, false, loader);
                Class<?>[] paramTypes = new Class<?>[sig.paramTypes.size()];
                for (int i = 0; i < paramTypes.length; i++) {
                    paramTypes[i] = resolveType(loader, sig.paramTypes.get(i));
                }
                JsonNode ctorArgsNode = node.get("args");
                Object[] ctorArgs = new Object[paramTypes.length];
                for (int i = 0; i < paramTypes.length; i++) {
                    ctorArgs[i] = buildValue(loader, ctorArgsNode.get(i), paramTypes[i],
                            path + ".args[" + i + "]", env);
                }
                Constructor<?> ctor = cls.getDeclaredConstructor(paramTypes);
                ctor.setAccessible(true);
                Object instance = ctor.newInstance(ctorArgs);
                env.put(path, instance);
                return instance;
            }
        }
        throw new Skip("unsupported-input");
    }

    private static Object convertPrimitive(JsonNode node, Class<?> type) {
        int value = node.isBoolean() ? (node.asBoolean() ? 1 : 0) : node.asInt();
        if (type == boolean.class || type == Boolean.class) return (value & 1) != 0;
        if (type == byte.class || type == Byte.class) return (byte) value;
        if (type == short.class || type == Short.class) return (short) value;
        if (type == char.class || type == Character.class) return (char) value;
        if (type == long.class || type == Long.class) return (long) value;
        if (type == float.class || type == Float.class) return (float) value;
        if (type == double.class || type == Double.class) return (double) value;
        return value;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>[] params) throws NoSuchMethodException {
        for (Class<?> current = cls; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return cls.getMethod(name, params);
    }

    private static Class<?> resolveType(ClassLoader loader, String name) throws ClassNotFoundException {
        if (name.endsWith("[]")) {
            return Array.newInstance(resolveType(loader, name.substring(0, name.length() - 2)), 0).getClass();
        }
        return switch (name) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "char" -> char.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "void" -> void.class;
            default -> Class.forName(name, false, loader);
        };
    }
}
