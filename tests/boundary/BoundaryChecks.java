package bounds;

import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import static org.objectweb.asm.Opcodes.*;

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
                "catchMissing", "lambda", "fill"));
        var lines = Files.readAllLines(dir.resolve(run + ".tsv"));
        for (String line : lines.subList(1, lines.size())) {
            String[] row = line.split("\t");
            String sig = row[0];
            String name = sig.substring(sig.lastIndexOf(' ', sig.indexOf('(')) + 1, sig.indexOf('('));
            if (name.equals("$values")) continue;
            if (name.equals("fill")) {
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
                    case "initInterface" -> "interface-initializer";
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

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        if (args[0].equals("generate")) {
            makeLoop(dir);
            return;
        }
        results(dir, "abstract");
        results(dir, "refined");
        replay(dir.resolve("replay"));
        System.out.println("PASS: constructor inputs, initialization, missing types, lambda, OOM, switch and replay");
    }
}
