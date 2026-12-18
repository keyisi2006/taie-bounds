package bounds;

import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.type.ArrayType;

import static bounds.Dimensions.*;
import static bounds.Octagon.Range;

/** Normal-flow semantics. Integer arithmetic is checked before creating any affine alias. */
final class Transfer {
    private final Dimensions dims;

    Transfer(Dimensions dims) { this.dims = dims; }

    Octagon statement(Stmt stmt, Octagon in) {
        Fields fields = dims.fields;
        if (fields.enabled) {
            if (stmt instanceof New n && n.getRValue() instanceof NewInstance) return fields.allocate(n, in);
            if (stmt instanceof StoreField store) return fields.store(store, in);
            if (stmt instanceof LoadField load) {
                Var cell = fields.cells.get(fields.accesses.get(load));
                return cell == null ? in.forget(load.getLValue()) : copy(in, load.getLValue(), cell);
            }
            if (stmt instanceof Invoke call && !objectConstructor(call)) in = in.havoc();
        }
        ArrayAccess array = access(stmt);
        if (array != null) {
            in = in.afterAccess(array.getIndex(), array.getBase());
            if (in == null) return null;
        }
        if (!(stmt instanceof DefinitionStmt<?, ?> def)
                || !(def.getLValue() instanceof Var lhs) || lhs.isConst()) return in;
        RValue rhs = def.getRValue();
        if (lhs.getType() instanceof ArrayType) {
            if (rhs instanceof NewArray a) return allocate(in, lhs, a.getLength());
            if (rhs instanceof NewMultiArray a) return allocate(in, lhs, a.getLength(0));
            if (rhs instanceof Var v && v.getType() instanceof ArrayType) return copy(in, lhs, v);
            if (rhs instanceof CastExp c && c.getValue().getType() instanceof ArrayType)
                return copy(in, lhs, c.getValue());
            return in.forget(lhs);
        }
        if (dims.node(lhs) < 0) return in;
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

    private static boolean objectConstructor(Invoke call) {
        return call.isSpecial() && call.getMethodRef().getName().equals("<init>")
                && call.getMethodRef().getDeclaringClass().getName().equals("java.lang.Object");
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
                yield in.assign(x, in.binary(a, b, true));
            }
            case SUB -> {
                if (r.singleton()) yield affine(in, x, a, 1, -q);
                if (l.singleton()) yield affine(in, x, b, -1, p);
                yield in.assign(x, in.binary(a, b, false));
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
        if (div == null || div.result() != y || dims.node(x, div.divisor()) < 0) return true;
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
