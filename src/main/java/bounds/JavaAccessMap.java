package bounds;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Modifier;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static bounds.ReportModel.*;

/** Java source ranges for explicit array operations. No attribution or classpath is needed. */
final class JavaAccessMap {
    private record Site(Span span, int throughLine, int statementStart, int statementEnd,
                        String kind, String base, String index, boolean enhancedSource) {
        boolean covers(Finding f) {
            return kind.equals(f.accessKind()) && span.line() <= f.irLine() && f.irLine() <= throughLine;
        }

        // Reject mismatched source revisions when the IR retained a local name.
        // Tai-e numbers distinct locals with the same source name (e.g. i#1).
        boolean compatible(Finding f) {
            return kind.equals(f.accessKind()) && statementStart <= f.irLine() && f.irLine() <= statementEnd
                    && agrees(base, f.arrayVar()) && agrees(index, f.indexVar());
        }

        private static boolean agrees(String name, String ir) {
            return name == null || ir.startsWith("%") || ir.startsWith("$")
                    || ir.equals(name) || ir.startsWith(name + "#");
        }
    }

    private record Body(List<String> parameters, List<Site> sites) {}
    private final Map<String, List<Body>> bodies = new HashMap<>();

    static JavaAccessMap parse(SourceFile file) {
        // Keep line-only reports usable on a runtime without jdk.compiler.
        try {
            var compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) return new JavaAccessMap();
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
                var task = (JavacTask) compiler.getTask(null, manager, diagnostics, List.of("-proc:none"),
                        null, manager.getJavaFileObjectsFromPaths(List.of(file.path())));
                var result = new JavaAccessMap();
                for (var unit : task.parse()) {
                    if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR))
                        return new JavaAccessMap();
                    var scanner = result.new Scanner(unit, Trees.instance(task).getSourcePositions());
                    String pkg = unit.getPackageName() == null ? "" : unit.getPackageName() + ".";
                    for (Tree tree : unit.getTypeDecls())
                        if (tree instanceof ClassTree cls) scanner.collect(cls, pkg);
                }
                return result;
            }
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            // Source files are optional and may use a newer language level.
            return new JavaAccessMap();
        }
    }

    private static String typeName(String type) {
        int separator = Math.max(type.lastIndexOf('.'), type.lastIndexOf('$'));
        return type.substring(separator + 1);
    }

    private static String erased(Tree type) {
        if (type instanceof ArrayTypeTree a) return erased(a.getType()) + "[]";
        if (type instanceof ParameterizedTypeTree p) return erased(p.getType());
        if (type instanceof AnnotatedTypeTree a) return erased(a.getUnderlyingType());
        return typeName(type.toString());
    }

    /** IR indices are local to a method. Match the whole method when possible.
     * Compiler-generated operations can break that correspondence. In that
     * case restrict matching to unambiguous groups on the original IR line. */
    Map<Integer, Span> locate(MethodSig method, List<Finding> findings) {
        var candidates = bodies.getOrDefault(method.className() + "." + method.methodName(), List.of());
        if (candidates.isEmpty()) return Map.of();
        var params = method.paramTypes().stream().map(JavaAccessMap::typeName).toList();
        var exact = candidates.stream().filter(b -> params.equals(b.parameters())).toList();
        List<Site> sites = new ArrayList<>();
        for (Body body : candidates) {
            // Initializers can be compiled into multiple constructors.
            if (body.parameters() == null || exact.isEmpty() || exact.contains(body)) sites.addAll(body.sites());
        }

        Map<Integer, Span> result = new HashMap<>();
        findings.sort(Comparator.comparingInt(Finding::stmt));
        if (pair(findings, sites, result)) return result;
        record Group(int line, String kind) {}
        Map<Group, List<Finding>> groups = new LinkedHashMap<>();
        for (Finding f : findings)
            groups.computeIfAbsent(new Group(f.irLine(), f.accessKind()), k -> new ArrayList<>()).add(f);
        Set<Site> used = new HashSet<>();
        for (var group : groups.values()) {
            var local = sites.stream().filter(s -> !used.contains(s) && s.covers(group.get(0))).toList();
            // For (int x : m[i]), javac may also load the next element on
            // this line. Only the explicit selector has a source expression.
            int count = group.size();
            if (count == local.size() + 1 && !local.isEmpty() && local.get(local.size() - 1).enhancedSource()) {
                var last = group.get(count - 1);
                if (last.arrayVar().startsWith("%") && last.indexVar().startsWith("$")) count--;
            }
            if (pair(group.subList(0, count), local, result)) used.addAll(local);
        }
        return result;
    }

    private static boolean pair(List<Finding> ir, List<Site> sites, Map<Integer, Span> result) {
        if (ir.size() != sites.size()) return false;
        for (int i = 0; i < ir.size(); i++)
            if (!sites.get(i).compatible(ir.get(i))) return false;
        for (int i = 0; i < ir.size(); i++) result.put(ir.get(i).stmt(), sites.get(i).span());
        return true;
    }

    private final class Scanner extends TreeScanner<Void, List<Site>> {
        private final CompilationUnitTree unit;
        private final SourcePositions positions;
        private final LineMap lines;
        private Tree statement;

        Scanner(CompilationUnitTree unit, SourcePositions positions) {
            this.unit = unit;
            this.positions = positions;
            lines = unit.getLineMap();
        }

        void collect(ClassTree cls, String prefix) {
            String owner = prefix + cls.getSimpleName();
            for (Tree member : cls.getMembers()) {
                if (member instanceof ClassTree nested) {
                    collect(nested, owner + "$");
                    continue;
                }
                List<Site> sites = new ArrayList<>();
                List<String> params = null;
                String name;
                if (member instanceof MethodTree method) {
                    name = method.getName().toString();
                    params = method.getParameters().stream().map(p -> erased(p.getType())).toList();
                    scan(method.getBody(), sites);
                } else if (member instanceof BlockTree block) {
                    name = block.isStatic() ? "<clinit>" : "<init>";
                    scan(block, sites);
                } else if (member instanceof VariableTree field) {
                    name = field.getModifiers().getFlags().contains(Modifier.STATIC) || cls.getKind() == Tree.Kind.INTERFACE
                            ? "<clinit>" : "<init>";
                    scan(field.getInitializer(), sites);
                } else continue;
                if (!sites.isEmpty()) bodies.computeIfAbsent(owner + "." + name, k -> new ArrayList<>())
                        .add(new Body(params, sites));
            }
        }

        // javac may attribute a read inside a multiline expression (such as
        // a method argument) to the line where the enclosing statement began.
        @Override public Void scan(Tree t, List<Site> out) {
            Tree previous = statement;
            // A nested statement owns its line range, even without braces.
            if (t instanceof StatementTree) statement = t instanceof BlockTree ? null : t;
            Void result = super.scan(t, out);
            statement = previous;
            return result;
        }

        // A local/anonymous class or lambda has its own bytecode method.
        @Override public Void visitClass(ClassTree t, List<Site> out) { return null; }
        @Override public Void visitLambdaExpression(LambdaExpressionTree t, List<Site> out) { return null; }

        @Override public Void visitForLoop(ForLoopTree t, List<Site> out) {
            scan(t.getInitializer(), out);
            scan(t.getCondition(), out);
            scan(t.getStatement(), out);
            return scan(t.getUpdate(), out);
        }

        private static ExpressionTree unwrap(ExpressionTree t) {
            while (t instanceof ParenthesizedTree p) t = p.getExpression();
            return t;
        }

        private static String identifier(ExpressionTree expr) {
            return unwrap(expr) instanceof IdentifierTree id ? id.getName().toString() : null;
        }

        private void emit(ArrayAccessTree a, Tree operation, String kind, List<Site> out) {
            long start = positions.getStartPosition(unit, a), end = positions.getEndPosition(unit, a);
            int first = (int) lines.getLineNumber(start), last = (int) lines.getLineNumber(end - 1);
            // Offsets in String and JS are UTF-16 units. getColumnNumber expands tabs.
            Span span = new Span(first, (int) (start - lines.getStartPosition(first)),
                    last, (int) (end - lines.getStartPosition(last)));
            // A store can inherit the last RHS line even when its LHS is above it.
            int through = (int) lines.getLineNumber(positions.getEndPosition(unit, operation) - 1);
            // A condition may inherit the header line, never a line in the body.
            Tree startTree = statement, endTree = statement;
            if (statement instanceof IfTree t) endTree = t.getCondition();
            if (statement instanceof WhileLoopTree t) endTree = t.getCondition();
            if (statement instanceof DoWhileLoopTree t) startTree = endTree = t.getCondition();
            if (statement instanceof ForLoopTree t) endTree = t.getCondition();
            if (statement instanceof EnhancedForLoopTree t) endTree = t.getExpression();
            if (statement instanceof SwitchTree t) endTree = t.getExpression();
            if (statement instanceof SynchronizedTree t) endTree = t.getExpression();
            int from = startTree == null ? first : (int) lines.getLineNumber(positions.getStartPosition(unit, startTree));
            int to = endTree == null ? through : (int) lines.getLineNumber(positions.getEndPosition(unit, endTree) - 1);
            boolean enhancedSource = statement instanceof EnhancedForLoopTree loop && unwrap(loop.getExpression()) == a;
            out.add(new Site(span, through, from, to, kind, identifier(a.getExpression()),
                    identifier(a.getIndex()), enhancedSource));
        }

        @Override public Void visitArrayAccess(ArrayAccessTree a, List<Site> out) {
            super.visitArrayAccess(a, out);
            emit(a, a, "read", out);
            return null;
        }

        @Override public Void visitAssignment(AssignmentTree t, List<Site> out) {
            if (!(unwrap(t.getVariable()) instanceof ArrayAccessTree a)) return super.visitAssignment(t, out);
            // Evaluate the address, then RHS (including nested stores), then store.
            super.visitArrayAccess(a, out);
            scan(t.getExpression(), out);
            emit(a, t, "write", out);
            return null;
        }

        @Override public Void visitCompoundAssignment(CompoundAssignmentTree t, List<Site> out) {
            super.visitCompoundAssignment(t, out);
            if (unwrap(t.getVariable()) instanceof ArrayAccessTree a) emit(a, t, "write", out);
            return null;
        }

        @Override public Void visitUnary(UnaryTree t, List<Site> out) {
            super.visitUnary(t, out);
            var kind = t.getKind();
            if ((kind == Tree.Kind.PREFIX_INCREMENT || kind == Tree.Kind.PREFIX_DECREMENT
                    || kind == Tree.Kind.POSTFIX_INCREMENT || kind == Tree.Kind.POSTFIX_DECREMENT)
                    && unwrap(t.getExpression()) instanceof ArrayAccessTree a) emit(a, t, "write", out);
            return null;
        }
    }
}
