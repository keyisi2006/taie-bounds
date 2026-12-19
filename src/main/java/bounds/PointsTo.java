package bounds;

import pascal.taie.ir.exp.*;
import pascal.taie.ir.stmt.New;
import pascal.taie.language.classes.JField;
import pascal.taie.language.type.ClassType;

import java.util.*;

/**
 * Reference-only part of the A5 domain. Object identity is an allocation site,
 * independent of context. External roots have no allocation in the application.
 * Array lengths live exclusively in the numeric domain.
 */
final class PointsTo {
    private PointsTo() {}

    record Obj(New site, Var parameter) {
        static final Obj UNKNOWN = new Obj(null, null);
        static Obj allocated(New site) { return new Obj(site, null); }
        static Obj external(Var param) { return new Obj(null, param); }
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

    enum Count {
        ZERO, ONE, MANY;
        Count increment() { return this == ZERO ? ONE : MANY; }
        Count join(Count other) { return ordinal() >= other.ordinal() ? this : other; }
    }

    // A must fact in addition to the may set: every represented reference, if
    // non-null, still denotes its site's most recent allocation. No second Obj.
    // Keep a null alternative separate from the allocation sites. A single
    // non-null site in a may-set need not identify a formal on every path.
    record Refs(Set<Obj> objects, boolean latest, boolean nullable) {
        static final Refs TOP = new Refs(Set.of(Obj.UNKNOWN), false, true);
        static final Refs NULL = new Refs(Set.of(), true, true);

        static Refs of(Obj obj) { return new Refs(Set.of(obj), true, false); }
        boolean unknown() { return objects.contains(Obj.UNKNOWN); }

        Refs join(Refs other) {
            if (equals(other)) return this;
            if (unknown() || other.unknown()) return TOP;
            var union = new LinkedHashSet<>(objects);
            union.addAll(other.objects);
            return new Refs(Collections.unmodifiableSet(union), latest && other.latest, nullable || other.nullable);
        }

        Refs retire(Set<Obj> allocated) {
            return latest && !Collections.disjoint(objects, allocated) ? new Refs(objects, false, nullable) : this;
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
        final Map<Obj, Count> allocations = new LinkedHashMap<>();
        final Set<Obj> allocatedHere = new LinkedHashSet<>();
        boolean exceptional;

        State copy() {
            var copy = new State();
            copy.refs.putAll(refs);
            copy.allocations.putAll(allocations);
            copy.allocatedHere.addAll(allocatedHere);
            copy.exceptional = exceptional;
            return copy;
        }

        State heap() {
            var heap = new State();
            refs.forEach((loc, value) -> {
                if (loc instanceof HeapLoc) heap.refs.put(loc, value);
            });
            heap.allocations.putAll(allocations);
            heap.exceptional = exceptional;
            return heap;
        }

        Count count(Obj obj) {
            return exceptional ? Count.MANY : allocations.getOrDefault(obj, Count.ZERO);
        }

        Refs read(Loc loc) { return refs.getOrDefault(loc, Refs.TOP); }

        Refs read(Var var) {
            if (var.isConst() && var.getConstValue() instanceof NullLiteral) return Refs.NULL;
            return read(new Local(var));
        }

        void write(Loc loc, Refs value) {
            if (value.unknown()) refs.remove(loc);
            else refs.put(loc, value);
        }

        void set(Var var, Refs value) { write(new Local(var), value); }

        void parameter(Var var, boolean nullable) {
            Obj obj = Obj.external(var);
            allocations.put(obj, Count.ONE);
            set(var, new Refs(Set.of(obj), true, nullable));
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
            Refs result = new Refs(Set.of(), true, false);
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
                if (joined.unknown()) it.remove();
                else entry.setValue(joined);
            }
            for (var loc : access.locations) if (access.strong(loc)) write(loc, value);
        }

        void allocate(New site) {
            Obj obj = Obj.allocated(site);
            Count old = count(obj);
            allocations.put(obj, old.increment());
            allocatedHere.add(obj);
            if (old != Count.ZERO) {
                Set<Obj> retired = Set.of(obj);
                refs.replaceAll((loc, value) -> value.retire(retired));
            }
            var type = ((NewInstance) site.getRValue()).getType();
            for (var c = type.getJClass(); c != null; c = c.getSuperClass()) {
                for (JField f : c.getDeclaredFields()) {
                    if (f.isStatic() || !(f.getType() instanceof ClassType)) continue;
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
            if (!result.exceptional) {
                result.allocations.keySet().removeIf(o ->
                        !allocations.containsKey(o) && !exit.allocatedHere.contains(o));
                allocations.forEach((o, count) -> result.allocations.merge(o, count, Count::join));
                result.refs.keySet().removeIf(loc -> loc instanceof InstanceField f
                        && !result.allocations.containsKey(f.object));
                result.refs.replaceAll((loc, value) -> result.visible(value));
            }
            result.allocatedHere.addAll(allocatedHere);
            result.allocatedHere.addAll(exit.allocatedHere);
            refs.forEach((loc, value) -> {
                if (loc instanceof Local) result.write(loc, exit.exceptional
                        ? new Refs(value.objects, false, value.nullable) : value.retire(exit.allocatedHere));
            });
            return result;
        }

        Refs visible(Refs value) {
            if (exceptional || value.unknown() || allocations.keySet().containsAll(value.objects)) return value;
            var retained = new LinkedHashSet<>(value.objects);
            retained.retainAll(allocations.keySet());
            return new Refs(Collections.unmodifiableSet(retained), value.latest, value.nullable);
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
                    if (joined.unknown()) it.remove();
                    else e.setValue(joined);
                    changed = true;
                }
            }
            for (var e : other.refs.entrySet()) {
                if (absent(e.getKey()) && refs.putIfAbsent(e.getKey(), e.getValue()) == null) changed = true;
            }
            for (var e : other.allocations.entrySet()) {
                Count joined = count(e.getKey()).join(e.getValue());
                if (joined != count(e.getKey())) {
                    allocations.put(e.getKey(), joined);
                    changed = true;
                }
            }
            if (!exceptional && other.exceptional) {
                exceptional = true;
                changed = true;
            }
            changed |= allocatedHere.addAll(other.allocatedHere);
            return changed;
        }
    }
}
