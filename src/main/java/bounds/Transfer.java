package bounds;

import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;

import static bounds.Dimensions.*;
import static bounds.Octagon.Range;

/** Normal and failing transfers. A failed assignment leaves the old target intact. */
final class Transfer {
    private final Dimensions dims;

    Transfer(Dimensions dims) { this.dims = dims; }

    Octagon failure(Stmt stmt, ExceptionFlow.Kind kind, Octagon in) {
        if (!kind.exact()) {
            // An opaque call may have executed an arbitrary prefix. Its result
            // and any rebindings of the assignment target have not happened.
            return stmt instanceof Invoke && kind.equals(ExceptionFlow.any()) ? in.havoc() : in;
        }
        return switch (kind.type().getName()) {
            case "java.lang.ArithmeticException" -> {
                if (!(stmt instanceof Binary b)) yield in;
                var divisor = ((ArithmeticExp) b.getRValue()).getOperand2();
                yield integer(divisor) ? in.restrictTo(divisor, new Range(0, 0)) : in;
            }
            case "java.lang.NegativeArraySizeException" -> {
                if (!(stmt instanceof New n)) yield in;
                var sizes = n.getRValue() instanceof NewMultiArray m
                        ? m.getLengths() : java.util.List.of(((NewArray) n.getRValue()).getLength());
                Octagon failed = null;
                for (Var size : sizes) {
                    var neg = in.restrictTo(size, new Range(Integer.MIN_VALUE, -1));
                    failed = failed == null ? neg : failed.join(neg);
                }
                yield failed;
            }
            case "java.lang.ArrayIndexOutOfBoundsException" -> {
                var a = access(stmt);
                if (a == null) yield in;
                var negative = in.restrictTo(a.getIndex(), new Range(Integer.MIN_VALUE, -1));
                var high = in.copy();
                high = high.assume(a.getBase(), 1, a.getIndex(), 0) ? high.close() : null;
                yield negative == null ? high : negative.join(high);
            }
            case "java.lang.ArrayStoreException" -> {
                var a = access(stmt);
                yield a == null ? in : in.afterAccess(a.getIndex(), a.getBase());
            }
            default -> in;
        };
    }

    Octagon statement(Stmt stmt, Octagon in) {
        var heap = dims.heap;
        if (stmt instanceof Invoke call) {
            if (JavaModel.exits(call)) return null;
            Range result = heap.owner.model.enumResult(call);
            if (result != null) return call.getResult() == null ? in : in.assign(call.getResult(), result);
        }
        if (heap.enabled && !(stmt instanceof StoreField)) in = heap.paths.apply(stmt, in);
        if (stmt instanceof Invoke call) {
            Var source = JavaModel.arrayClone(call);
            if (source != null) return call.getResult() == null ? in : copy(in, call.getResult(), source);
        }
        if (heap.enabled) {
            if (stmt instanceof New n && n.getRValue() instanceof NewInstance) return heap.allocate(n, in);
            if (stmt instanceof StoreField store) return heap.store(store, in);
            if (stmt instanceof LoadField load) return heap.load(load, in);
            if (stmt instanceof Invoke call && !PointerAnalysis.objectConstructor(call)) in = in.havoc();
        }
        ArrayAccess array = access(stmt);
        if (array != null) {
            in = in.afterAccess(array.getIndex(), array.getBase());
            if (in == null) return null;
        }
        if (!(stmt instanceof DefinitionStmt<?, ?> def)
                || !(def.getLValue() instanceof Var lhs) || lhs.isConst()) return in;
        RValue rhs = def.getRValue();
        if (heap.owner.model.carriesLength(lhs)) {
            if (rhs instanceof NewArray a) return allocate(in, lhs, a.getLength());
            if (rhs instanceof NewMultiArray a) {
                for (Var size : a.getLengths()) {
                    in = in.restrictTo(size, Range.LENGTH);
                    if (in == null) return null;
                }
                return copy(in, lhs, a.getLength(0));
            }
            if (rhs instanceof Var v && heap.owner.model.carriesLength(v)) return copy(in, lhs, v);
            if (rhs instanceof CastExp c && heap.owner.model.carriesLength(c.getValue()))
                return copy(in, lhs, c.getValue());
            return in.forget(lhs);
        }
        if (in.space.node(lhs) < 0) return in;
        if (rhs instanceof IntLiteral c) return in.assign(lhs, new Range(c.getValue(), c.getValue()));
        if (rhs instanceof Var v && integer(v)) return copy(in, lhs, v);
        if (rhs instanceof ArrayLengthExp len) return copy(in, lhs, len.getBase());
        if (rhs instanceof ArithmeticExp ar && integer(ar.getOperand1()))
            return arithmetic(in, lhs, ar);
        if (rhs instanceof NegExp neg && integer(neg.getValue()))
            return affine(in, lhs, neg.getValue(), -1, 0);
        // Loads, unmodelled casts, calls and other unknown definitions kill the old value.
        return in.forget(lhs);
    }

    private static Octagon allocate(Octagon in, Var lhs, Var length) {
        Octagon ok = in.restrictTo(length, Range.LENGTH);
        return ok == null ? null : copy(ok, lhs, length);
    }

    private static Octagon copy(Octagon in, Var x, Var y) {
        return affine(in, x, y, 1, 0);
    }

    private static Octagon affine(Octagon in, Var x, Var y, long k, long c) {
        return in.assign(x, in.range(y).times(k).plus(c), y, k, c);
    }

    private static Octagon arithmetic(Octagon in, Var x, ArithmeticExp e) {
        Var a = e.getOperand1(), b = e.getOperand2();
        Range l = in.range(a), r = in.range(b);
        long p = l.low(), q = r.low();
        return switch (e.getOperator()) {
            case ADD -> {
                if (r.singleton()) yield affine(in, x, a, 1, q);
                if (l.singleton()) yield affine(in, x, b, 1, p);
                yield in.assignBinary(x, a, b, true);
            }
            case SUB -> {
                if (r.singleton()) yield affine(in, x, a, 1, -q);
                if (l.singleton()) yield affine(in, x, b, -1, p);
                yield in.assignBinary(x, a, b, false);
            }
            case MUL -> {
                if (r.singleton()) yield affine(in, x, a, q, 0);
                if (l.singleton()) yield affine(in, x, b, p, 0);
                long v = p * q, w = p * r.high(), t = l.high() * q, u = l.high() * r.high();
                yield in.assign(x, new Range(Math.min(Math.min(v, w), Math.min(t, u)),
                        Math.max(Math.max(v, w), Math.max(t, u))));
            }
            case DIV -> {
                if (!r.singleton()) yield in.forget(x);
                if (q == 0) yield null;
                if (q == 1 || q == -1) yield affine(in, x, a, q, 0);
                long v = p / q, w = l.high() / q;
                yield in.assign(x, new Range(Math.min(v, w), Math.max(v, w)));
            }
            case REM -> {
                if (!r.singleton()) yield in.forget(x);
                if (q == 0) yield null;
                long limit = Math.abs(q) - 1;
                yield in.assign(x, new Range(p < 0 ? -limit : 0, l.high() > 0 ? limit : 0));
            }
        };
    }

    Octagon edge(CFGEdge<Stmt> edge, Octagon out) {
        if (out == null) return null;
        if (edge.isSwitchCase()) {
            int c = edge.getCaseValue();
            return out.restrictTo(((SwitchStmt) edge.source()).getVar(), new Range(c, c));
        }
        if (!(edge.source() instanceof If branch)) return out;
        ConditionExp cond = branch.getCondition();
        Var a = cond.getOperand1(), b = cond.getOperand2();
        if (!integer(a) || !integer(b)) return out;
        ConditionExp.Op op = edge.getKind() == CFGEdge.Kind.IF_TRUE
                ? cond.getOperator() : negate(cond.getOperator());
        if (op == ConditionExp.Op.NE) {
            // A disequality is convex when the ordering is already known.
            if (out.upper(a, b, false) <= 0) op = ConditionExp.Op.LT;
            else if (out.upper(b, a, false) <= 0) op = ConditionExp.Op.GT;
            else return out;
        }
        Octagon next = out.copy();
        Division div = dims.divisions.get(branch);
        boolean possible = switch (op) {
            case LE -> le(next, a, b, 0, div);
            case LT -> le(next, a, b, -1, div);
            case GE -> le(next, b, a, 0, div);
            case GT -> le(next, b, a, -1, div);
            case EQ -> le(next, a, b, 0, div) && le(next, b, a, 0, div);
            case NE -> throw new AssertionError();
        };
        return possible ? next.close() : null;
    }

    private boolean le(Octagon d, Var x, Var y, int offset, Division div) {
        if (!d.assume(x, 1, y, offset)) return false;
        if (div == null || div.result() != y || d.space.node(x, div.divisor()) < 0) return true;
        // x - offset <= trunc(t/k). If x - offset is positive, the true branch
        // implies t >= 0. Otherwise a negative numerator can truncate to zero.
        if (d.range(div.dividend()).low() >= 0 || d.range(x).low() - offset >= 1) {
            return d.assume(x, div.divisor(), div.dividend(), (long) div.divisor() * offset);
        }
        return true;
    }

    private static ConditionExp.Op negate(ConditionExp.Op op) {
        return switch (op) {
            case LE -> ConditionExp.Op.GT;
            case LT -> ConditionExp.Op.GE;
            case GE -> ConditionExp.Op.LT;
            case GT -> ConditionExp.Op.LE;
            case EQ -> ConditionExp.Op.NE;
            case NE -> ConditionExp.Op.EQ;
        };
    }
}
