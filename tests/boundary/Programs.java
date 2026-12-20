/** Entrypoints analyzed without the test driver or the missing dependencies. */
class OpenBase {
    OpenBase(int[] a) {
        int i = index();
        if (a.length > 0) a[i] = 1;
    }
    int index() { return 0; }
}

final class CopyBox {
    final int len;
    CopyBox() { len = 1; }
    CopyBox(CopyBox other) {
        int[] a = new int[1];
        if (other != null) a[other.len - 1] = 1;
        len = 1;
    }
}

interface Ancestor {
    int token = Trigger.initialize();
    default void ping() {}
}
interface Child extends Ancestor {}
class InitChild implements Child {}
class Trigger {
    static int index;
    static int initialize() { index = 3; return 0; }
    static void initInterface() {
        index = 0;
        int[] a = new int[1];
        new InitChild();
        a[index] = 1;
    }
}

interface MissingParent {}
interface KnownChild extends MissingParent {}
final class WithMissingParent implements KnownChild {}
class MissingInterfaceCase {
    static void missingInterface() {
        new WithMissingParent();
        int[] a = new int[1];
        a[1] = 1;
    }
}

class Alloc {
    static int[] allocate(int n) { return new int[n]; }

    static void handlerInCaller(int n) {
        int[] a = new int[1];
        int i = 0;
        try { allocate(n); }
        catch (OutOfMemoryError e) { i = 10; }
        a[i] = 1;
    }

    static void objectFailure() {
        int[] a = new int[1];
        int i = 0;
        try { new Object(); }
        catch (OutOfMemoryError e) { i = 1; }
        a[i] = 1;
    }

    static void cloneFailure(int[] source) {
        int[] a = new int[1];
        int i = 0;
        try { source.clone(); }
        catch (Error e) { i = 1; }
        a[i] = 1;
    }
}

enum Early {
    INSTANCE;
    Early() {
        try { Early.values(); }
        catch (NullPointerException e) {
            int[] a = new int[1];
            a[1] = 1;
        }
    }
}

class Parent { static int index; }
class Missing extends Parent {
    static int marker;
    static { Parent.index = 3; }
}
class MissingException extends RuntimeException {}
class ChildException extends MissingException {}
class Partial {
    static void inherited() {
        Parent.index = 0;
        Missing.index = 8;
        int[] a = new int[1];
        a[Parent.index] = 1;
    }
    static void initMissing() {
        Parent.index = 0;
        int tmp = Missing.marker;
        int[] a = new int[1];
        a[Parent.index] = 1;
    }
    static void catchMissing(ChildException e) {
        if (e == null) return;
        try { throw e; }
        catch (RuntimeException ex) {
            int[] a = new int[1];
            a[1] = 1;
        }
    }
}

interface Index { int pos(); }
final class Zero implements Index { public int pos() { return 0; } }
class Dynamic {
    static void lambda() {
        Index f = () -> 3;
        int[] a = new int[1];
        a[f.pos()] = 1;
    }
}

// Only the reader can throw here. Both target orders must recover p.index
// on the exceptional return, even when the receiver has no precise heap cell.
class Position { int index; }
interface Action { void run(Position p); }
class Reader implements Action {
    public void run(Position p) { if (p.index == 0) throw null; }
}
class Writer implements Action {
    public void run(Position p) { p.index = 5; }
}
class Order {
    static native Position get();
    static void readFirst(boolean b) {
        Position p = get();
        Action action = b ? new Reader() : new Writer();
        p.index = 0;
        int[] a = new int[1];
        try { action.run(p); }
        catch (NullPointerException e) { a[p.index] = 1; }
    }
    static void writeFirst(boolean b) {
        Position p = get();
        Action action = b ? new Writer() : new Reader();
        p.index = 0;
        int[] a = new int[1];
        try { action.run(p); }
        catch (NullPointerException e) { a[p.index] = 1; }
    }
}
