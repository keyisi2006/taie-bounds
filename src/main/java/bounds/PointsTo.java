package bounds;

import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.If;
import pascal.taie.ir.stmt.New;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.ReferenceType;

import java.util.*;

/**
 * Reference-only part of the A5 domain. Object identity is an allocation site,
 * independent of context. External roots have no allocation in the application.
 * Array lengths live exclusively in the numeric domain.
 */
final class PointsTo {
    private PointsTo() {}

    // id is a dense, analysis-local index (one per allocation site or external root).
    record Obj(New site, Var parameter, int id) {
        static final Obj UNKNOWN = new Obj(null, null, -1);
        boolean input() { return parameter != null; }
    }

    sealed interface Loc {}
    record Local(Var var) implements Loc {}
    enum ReturnValue implements Loc { INSTANCE }

    sealed interface HeapLoc extends Loc {
        JField field();
        default boolean summary() { return false; }
    }
    record StaticField(JField field) implements HeapLoc {}
    // With multiple allocations the regular cell describes the latest instance.
    // A summary, when demanded, also includes the values of older instances.
    record InstanceField(Obj object, JField field, boolean summary) implements HeapLoc {}

    enum Count { ZERO, ONE, MANY }

    private static boolean union(BitSet dest, BitSet src) {
        int before = dest.cardinality();
        dest.or(src);
        return before != dest.cardinality();
    }

    // A must fact in addition to the may set: every represented reference, if
    // non-null, still denotes its site's most recent allocation. No second Obj.
    // Keep a null alternative separate from the allocation sites. A single
    // non-null site in a may-set need not identify a formal on every path.
    record Refs(Set<Obj> objects, boolean latest, boolean nullable) {
        // A shared exit can initially contain only another caller's objects.
        // BOTTOM has neither a null nor a non-null alternative. It is the
        // identity for join, not an unknown receiver for dispatch.
        static final Refs BOTTOM = new Refs(Set.of(), true, false);
        static final Refs TOP = new Refs(Set.of(Obj.UNKNOWN), false, true);
        // Arrays need no allocation-site identity here, but a freshly created
        // array cannot cause a null dereference on its next use.
        static final Refs NON_NULL = new Refs(Set.of(Obj.UNKNOWN), false, false);
        static final Refs NULL = new Refs(Set.of(), true, true);

        static Refs of(Obj obj) { return new Refs(Set.of(obj), true, false); }
        boolean unknown() { return objects.contains(Obj.UNKNOWN); }

        boolean onlyNull() { return nullable && objects.isEmpty(); }

        Refs join(Refs other) {
            if (equals(other)) return this;
            if (unknown() || other.unknown()) return nullable || other.nullable ? TOP : NON_NULL;
            var union = new LinkedHashSet<>(objects);
            union.addAll(other.objects);
            return new Refs(Collections.unmodifiableSet(union), latest && other.latest, nullable || other.nullable);
        }

        Refs retire(BitSet allocated) {
            if (latest) for (Obj obj : objects)
                if (allocated.get(obj.id)) return new Refs(objects, false, nullable);
            return this;
        }
    }

    /** An empty list means the owner is unknown. Writes then affect every
     * tracked cell of the declaration. Normal reads use only the listed cells. */
    record Access(JField field, List<HeapLoc> locations) {
        boolean strong(HeapLoc loc) {
            return !loc.summary() && locations.size() == 1 && locations.get(0).equals(loc);
        }

        boolean mayAlias(Access other) {
            if (field != other.field) return false;
            return other.locations.isEmpty() || other.locations.stream().anyMatch(this::mayWrite);
        }

        boolean mustAlias(Access other) {
            return locations.size() == 1 && strong(locations.get(0)) && other.strong(locations.get(0));
        }

        boolean mayWrite(HeapLoc loc) {
            if (loc.field() != field) return false;
            if (locations.isEmpty() || loc instanceof StaticField) return true;
            Obj other = ((InstanceField) loc).object();
            for (HeapLoc target : locations) {
                Obj obj = ((InstanceField) target).object();
                // Distinct parameters of an externally entered method may alias.
                if (obj.equals(other) || obj.input() && other.input()) return true;
            }
            return false;
        }
    }

    /** Absence in refs denotes unknown. Explicit null is the empty points-to set.
     * Counts, in contrast, start at zero and count allocations along paths. */
    static final class State {
        final Map<Loc, Refs> refs = new LinkedHashMap<>();
        // ZERO, ONE, MANY encoded as two monotone sets. Both kinds of return
        // need the exact sites allocated since entry, even on a throwing path.
        final BitSet allocated = new BitSet();
        final BitSet repeated = new BitSet();
        final BitSet allocatedHere = new BitSet();

        State copy() {
            var copy = new State();
            copy.refs.putAll(refs);
            copy.allocated.or(allocated);
            copy.repeated.or(repeated);
            copy.allocatedHere.or(allocatedHere);
            return copy;
        }

        State heap() {
            var heap = new State();
            refs.forEach((loc, value) -> {
                if (loc instanceof HeapLoc) heap.refs.put(loc, value);
            });
            heap.allocated.or(allocated);
            heap.repeated.or(repeated);
            return heap;
        }

        Count count(Obj obj) {
            return repeated.get(obj.id) ? Count.MANY : allocated.get(obj.id) ? Count.ONE : Count.ZERO;
        }

        Refs read(Loc loc) { return refs.getOrDefault(loc, Refs.TOP); }

        Refs read(Var var) {
            if (var.isConst()) return var.getConstValue() instanceof NullLiteral ? Refs.NULL : Refs.NON_NULL;
            return read(new Local(var));
        }

        // The empty set with nullable=true is exactly null. An unknown
        // non-null object still has UNKNOWN in its points-to set.
        State assumeNull(Var v, boolean isNull) {
            Refs refs = read(v);
            if (isNull ? !refs.nullable : refs.objects.isEmpty()) return null;
            if (isNull ? refs.onlyNull() : !refs.nullable) return this;
            State out = copy();
            out.set(v, isNull ? Refs.NULL : new Refs(refs.objects, refs.latest, false));
            return out;
        }

        State branch(If test, boolean taken) {
            var cond = test.getCondition();
            Var x = cond.getOperand1(), y = cond.getOperand2();
            if (!(x.getType() instanceof ReferenceType) || !(y.getType() instanceof ReferenceType)) return this;
            boolean equal = (cond.getOperator() == ConditionExp.Op.EQ) == taken;
            if (x == y) return equal ? this : null;
            Refs a = read(x), b = read(y);
            if (a.onlyNull()) return assumeNull(y, equal);
            if (b.onlyNull()) return assumeNull(x, equal);
            // x == y propagates definite non-nullness in either direction.
            // x != y alone says nothing when both may be non-null.
            if (equal && !a.nullable) return assumeNull(y, false);
            if (equal && !b.nullable) return assumeNull(x, false);
            return this;
        }

        void write(Loc loc, Refs value) {
            if (value.unknown() && value.nullable) refs.remove(loc);
            else refs.put(loc, value);
        }

        void set(Var var, Refs value) { write(new Local(var), value); }

        void parameter(Obj obj, boolean nullable) {
            allocated.set(obj.id);
            set(obj.parameter, new Refs(Set.of(obj), true, nullable));
        }

        Access access(FieldAccess field, JField declaration) {
            if (field instanceof StaticFieldAccess)
                return new Access(declaration, List.of(new StaticField(declaration)));
            return access(((InstanceFieldAccess) field).getBase(), declaration);
        }

        Access access(Var var, JField declaration) {
            Refs base = read(var);
            List<HeapLoc> locations = new ArrayList<>();
            if (!base.unknown()) {
                for (Obj obj : base.objects) {
                    boolean summary = count(obj) == Count.MANY && !base.latest;
                    locations.add(new InstanceField(obj, declaration, summary));
                }
            }
            return new Access(declaration, List.copyOf(locations));
        }

        Refs load(Access access) {
            if (access.locations.isEmpty()) return Refs.TOP;
            Refs result = Refs.BOTTOM;
            for (var loc : access.locations) result = result.join(read(loc));
            return result;
        }

        void store(Access access, Refs value) {
            // Weak stores to absent cells leave them unknown.
            for (var it = refs.entrySet().iterator(); it.hasNext();) {
                var entry = it.next();
                if (!(entry.getKey() instanceof HeapLoc loc) || !access.mayWrite(loc) || access.strong(loc))
                    continue;
                var joined = entry.getValue().join(value);
                if (joined.unknown() && joined.nullable) it.remove();
                else entry.setValue(joined);
            }
            for (var loc : access.locations) if (access.strong(loc)) write(loc, value);
        }

        void allocate(Obj obj) {
            New site = obj.site;
            Count old = count(obj);
            allocated.set(obj.id);
            allocatedHere.set(obj.id);
            if (old != Count.ZERO) {
                repeated.set(obj.id);
                refs.replaceAll((loc, value) -> value.latest && value.objects.contains(obj)
                        ? new Refs(value.objects, false, value.nullable) : value);
            }
            var type = ((NewInstance) site.getRValue()).getType();
            for (var c = type.getJClass(); c != null; c = c.getSuperClass()) {
                for (JField f : c.getDeclaredFields()) {
                    if (f.isStatic() || !(f.getType() instanceof ReferenceType)) continue;
                    write(new InstanceField(obj, f, false), Refs.NULL);
                    if (old == Count.ZERO) write(new InstanceField(obj, f, true), Refs.NULL);
                }
            }
            set(site.getLValue(), Refs.of(obj));
        }

        void invalidateHeap() {
            refs.keySet().removeIf(loc -> loc instanceof HeapLoc);
        }

        State resume(State exit) {
            State result = exit.heap();
            // Restore only objects that existed here or can be created by the
            // call. Another caller's allocation cannot appear on this return.
            result.allocated.and(exit.allocatedHere);
            result.allocated.or(allocated);
            result.repeated.and(result.allocated);
            result.repeated.or(repeated);
            result.refs.keySet().removeIf(loc -> loc instanceof InstanceField f
                    && !result.allocated.get(f.object.id));
            result.refs.replaceAll((loc, value) -> result.visible(value));
            result.allocatedHere.or(allocatedHere);
            result.allocatedHere.or(exit.allocatedHere);
            refs.forEach((loc, value) -> {
                if (loc instanceof Local) result.write(loc, value.retire(exit.allocatedHere));
            });
            return result;
        }

        Refs visible(Refs value) {
            if (!value.unknown()) for (Obj obj : value.objects) {
                if (!allocated.get(obj.id)) {
                    var retained = new LinkedHashSet<>(value.objects);
                    retained.removeIf(o -> !allocated.get(o.id));
                    if (retained.isEmpty()) return value.nullable ? Refs.NULL : Refs.BOTTOM;
                    return new Refs(Collections.unmodifiableSet(retained), value.latest, value.nullable);
                }
            }
            return value;
        }

        private boolean absent(Loc loc) {
            return loc instanceof InstanceField f && count(f.object) == Count.ZERO;
        }

        boolean join(State other) {
            boolean changed = false;
            // A field of an object not yet allocated on one path has no value
            // on that path. Distinguish this from an unknown value after havoc.
            for (var it = refs.entrySet().iterator(); it.hasNext();) {
                var e = it.next();
                if (other.absent(e.getKey())) continue;
                Refs joined = e.getValue().join(other.read(e.getKey()));
                if (!joined.equals(e.getValue())) {
                    if (joined.unknown() && joined.nullable) it.remove();
                    else e.setValue(joined);
                    changed = true;
                }
            }
            for (var e : other.refs.entrySet()) {
                if (absent(e.getKey()) && refs.putIfAbsent(e.getKey(), e.getValue()) == null) changed = true;
            }
            changed |= union(allocated, other.allocated);
            changed |= union(repeated, other.repeated);
            changed |= union(allocatedHere, other.allocatedHere);
            return changed;
        }
    }
}
