package bounds;

import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import static org.objectweb.asm.Opcodes.*;
import static bounds.ReportModel.*;

/** Small bytecode and report checks for behavior that is hard to express with javac. */
public class BoundaryChecks {
    private static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    // javac often inserts a separate goto. Here the only back edge is the
    // default arm of the switch itself.
    private static void makeLoop(Path dir) throws Exception {
        ClassWriter c = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        c.visit(V17, ACC_PUBLIC, "SwitchOnly", null, "java/lang/Object", null);
        MethodVisitor m = c.visitMethod(ACC_PUBLIC | ACC_STATIC, "fill", "([II)V", null, null);
        Label head = new Label(), end = new Label();
        m.visitCode();
        m.visitInsn(ICONST_0);
        m.visitVarInsn(ISTORE, 2);
        m.visitLabel(head);
        m.visitVarInsn(ILOAD, 2);
        m.visitVarInsn(ALOAD, 0);
        m.visitInsn(ARRAYLENGTH);
        m.visitJumpInsn(IF_ICMPGE, end);
        m.visitVarInsn(ALOAD, 0);
        m.visitVarInsn(ILOAD, 2);
        m.visitVarInsn(ILOAD, 1);
        m.visitInsn(IASTORE);
        m.visitIincInsn(2, 1);
        m.visitVarInsn(ILOAD, 1);
        m.visitLookupSwitchInsn(head, new int[]{1, 2}, new Label[]{end, end});
        m.visitLabel(end);
        m.visitInsn(RETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        c.visitEnd();
        Files.write(dir.resolve("SwitchOnly.class"), c.toByteArray());
    }

    private static void results(Path dir, String run) throws Exception {
        var remaining = new HashSet<>(List.of("OpenBase", "CopyBox", "initInterface", "Early",
                "handlerInCaller", "cloneFailure", "objectFailure", "inherited", "initMissing",
                "catchMissing", "missingInterface", "lambda", "fill", "readFirst", "writeFirst"));
        var lines = Files.readAllLines(dir.resolve(run + ".tsv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] row = line.split("\t");
            String sig = row[0];
            String name = sig.substring(sig.lastIndexOf(' ', sig.indexOf('(')) + 1, sig.indexOf('('));
            if (name.equals("$values")) continue;
            if (name.equals("fill") || name.equals("readFirst") || name.equals("writeFirst")) {
                check(row[6].equals("SAFE") && row[10].equals("-"), line);
                check(remaining.remove(name), line);
                continue;
            }
            if (name.equals("<init>")) name = sig.substring(1, sig.indexOf(':'));
            check(remaining.remove(name) && row[6].equals("UNKNOWN"), line);
            check(!row[10].contains("budget") && !row[10].contains("mismatch"), line);
            if (run.equals("refined")) {
                String reason = switch (name) {
                    case "OpenBase", "CopyBox" -> "object-input";
                    case "initInterface", "missingInterface" -> "interface-initializer";
                    case "handlerInCaller", "cloneFailure", "objectFailure" -> "oom-handler";
                    case "lambda" -> "dynamic-call";
                    default -> null;
                };
                if (reason != null) check(row[10].equals("smt-" + reason), line);
            }
        }
        check(remaining.isEmpty(), "Missing cases " + remaining);
        check(Files.readAllLines(dir.resolve(run + ".witnesses.tsv")).size() == 1, "Spurious witness");
    }

    private static void replay(Path dir) {
        String hang = "<ReplayCase: void slow()>";
        String fast = "<ReplayCase: void fast()>";
        String noLine = "<NoLines: void fail()>";
        String input = "{\"args\":[]}";
        var outcomes = WitnessReplay.verify(List.of(dir.toString()), List.of(
                new WitnessReplay.Spec(hang, 2, hang, input, ""),
                new WitnessReplay.Spec(fast, 3, fast, input, ""),
                new WitnessReplay.Spec(noLine, 1, noLine, input, ""),
                new WitnessReplay.Spec(fast, -1, fast, input, "")), 2000);
        check(outcomes.get(0).label().equals("MISMATCH:timeout"), outcomes);
        check(outcomes.get(1).verified(), outcomes);
        for (int i = 2; i < 4; i++) check(outcomes.get(i).label().equals("SKIPPED:no-line-info"), outcomes);
    }

    private static void reports(Path dir) throws Exception {
        var method = MethodSig.parse("<A: void f(int[][])>");
        for (String input : List.of("{\"args\":[[null,null]]}", "{\"args\":[{\"length\":2,\"elements\":{}}]}")) {
            String repro = formatRepro(method, input);
            check(repro.contains("new int[2][]"), repro);
        }
        String reason = explainNote("dimension-cap+smt-multi-array");
        check(reason.contains("多个维度") && !reason.contains("48"), reason);

        Path a = Files.createDirectory(dir.resolve("first")), b = Files.createDirectory(dir.resolve("second"));
        Files.writeString(a.resolve("Shared.java"), """
                package a;
                class Shared {
                    void run(int[] a, int i) {
                        if (
                            a[i] > 0) return;
                        while (
                            a[i] > 0) i++;
                        for (;
                            a[i] > 0; i++) {}
                    }
                }
                enum Color { ONE(new int[]{1}[0]); Color(int n) {} }
                """);
        Files.writeString(b.resolve("Shared.java"), "package b;\nclass Shared {}");
        var sources = SourceIndex.scan(List.of(a, b));
        for (String name : List.of("a.Shared", "b.Shared")) {
            var file = sources.find(name);
            check(sources.byDisplayPath(file.displayPath()) == file, file);
        }
        var file = sources.find("a.Shared");
        var map = JavaAccessMap.parse(file);
        // Simulate a line table pointing to the header, not the subexpression.
        var reads = new ArrayList<Finding>();
        for (int line : List.of(4, 6, 8, 12)) {
            var sig = MethodSig.parse(line == 12 ? "<a.Color: void <clinit>()>" : "<a.Shared: void run(int[],int)>");
            var f = new Finding("test", sig, line, line, "read", "a", "i", "UNKNOWN", "-", "-", 0, "-",
                    "", "", file.displayPath(), Span.lineOnly(line), List.of(), List.of());
            if (line == 12) {
                check(map.locate(sig, new ArrayList<>(List.of(f))).containsKey(line), f);
            } else reads.add(f);
        }
        var spans = map.locate(reads.get(0).method(), reads);
        for (var f : reads) check(spans.containsKey(f.stmt()) && spans.get(f.stmt()).line() == f.irLine() + 1, f);
        var state = new PointsTo.State();
        var other = PointsTo.Refs.of(new PointsTo.Obj(null, null, 3));
        var filtered = state.visible(other);
        check(filtered.equals(PointsTo.Refs.BOTTOM) && filtered.join(other).equals(other), filtered);
        check(state.visible(other.join(PointsTo.Refs.NULL)).onlyNull(), other);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        if (args[0].equals("generate")) {
            makeLoop(dir);
            return;
        }
        results(dir, "abstract");
        results(dir, "refined");
        replay(dir.resolve("replay"));
        reports(dir);
        System.out.println("PASS: report syntax, external source roots, multiline conditions, enum and visible aliases");
        System.out.println("PASS: constructor inputs, initialization, missing types, lambda, OOM, switch, dispatch order and replay");
    }
}
