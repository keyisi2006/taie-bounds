package bounds;

import org.sosy_lab.java_smt.api.*;
import pascal.taie.ir.exp.*;
import pascal.taie.language.type.*;

import static bounds.SymbolicState.*;

/** JVM int operations. A signed model value is the low 32 bits, even though
 * the SMT API returns a non-negative BigInteger for a bitvector. */
final class Bitvectors {
    static final FormulaType.BitvectorType BV = FormulaType.getBitvectorTypeWithSize(32);
    final BitvectorFormulaManager ints;
    final BooleanFormulaManager bool;
    final ArrayFormulaManager arrays;

    Bitvectors(FormulaManager fm) {
        ints = fm.getBitvectorFormulaManager();
        bool = fm.getBooleanFormulaManager();
        arrays = fm.getArrayFormulaManager();
    }

    BitvectorFormula bv(int value) { return ints.makeBitvector(32, value); }

    static boolean intLike(Type type) {
        return type == IntType.INT || type == BooleanType.BOOLEAN
                || type == ByteType.BYTE || type == ShortType.SHORT || type == CharType.CHAR;
    }

    BitvectorFormula narrow(BitvectorFormula value, Type type) {
        if (type == IntType.INT) return value;
        if (type == BooleanType.BOOLEAN) return ints.and(value, bv(1));
        if (type == ByteType.BYTE) return ints.extend(ints.extract(value, 7, 0), 24, true);
        if (type == ShortType.SHORT) return ints.extend(ints.extract(value, 15, 0), 16, true);
        if (type == CharType.CHAR) return ints.extend(ints.extract(value, 15, 0), 16, false);
        throw new Unsupported("numeric-type");
    }

    Value convert(Value value, Type type) {
        if (type instanceof ReferenceType && value instanceof Ref) return value;
        if (value instanceof IntValue i) return new IntValue(narrow(i.formula(), type));
        throw new Unsupported("conversion");
    }

    BitvectorFormula binary(BinaryExp exp, BitvectorFormula left, BitvectorFormula right) {
        if (exp instanceof ArithmeticExp arithmetic) {
            // The caller handles the exceptional case right == 0 first.
            return switch (arithmetic.getOperator()) {
                case ADD -> ints.add(left, right);
                case SUB -> ints.subtract(left, right);
                case MUL -> ints.multiply(left, right);
                case DIV -> ints.divide(left, right, true);
                case REM -> ints.remainder(left, right, true);
            };
        }
        if (exp instanceof BitwiseExp bits) {
            return switch (bits.getOperator()) {
                case AND -> ints.and(left, right);
                case OR -> ints.or(left, right);
                case XOR -> ints.xor(left, right);
            };
        }
        if (exp instanceof ShiftExp shift) {
            var distance = ints.and(right, bv(31));
            return switch (shift.getOperator()) {
                case SHL -> ints.shiftLeft(left, distance);
                case SHR -> ints.shiftRight(left, distance, true);
                case USHR -> ints.shiftRight(left, distance, false);
            };
        }
        throw new Unsupported("binary");
    }

    BooleanFormula compare(ConditionExp.Op op, Value a, Value b) {
        if (a instanceof Ref && b instanceof Ref) {
            if (op == ConditionExp.Op.EQ) return bool.makeBoolean(a == b);
            if (op == ConditionExp.Op.NE) return bool.makeBoolean(a != b);
        }
        if (!(a instanceof IntValue x) || !(b instanceof IntValue y)) throw new Unsupported("comparison");
        BitvectorFormula left = x.formula(), right = y.formula();
        return switch (op) {
            case EQ -> ints.equal(left, right);
            case NE -> bool.not(ints.equal(left, right));
            case LT -> ints.lessThan(left, right, true);
            case LE -> ints.lessOrEquals(left, right, true);
            case GT -> ints.greaterThan(left, right, true);
            case GE -> ints.greaterOrEquals(left, right, true);
        };
    }

    BooleanFormula inBounds(ArrayObject array, BitvectorFormula index) {
        return bool.and(ints.greaterOrEquals(index, bv(0), true), ints.lessThan(index, array.length(), true));
    }

    static int signed(Model model, BitvectorFormula formula) {
        var number = model.evaluate(formula);
        return number == null ? 0 : number.intValue();
    }
}
