/** Independent roots unless main or an explicit entry is selected. */
public class InterCases {
    // A guard in the caller protects an access two calls below.
    public static void forward(int[] a, int i) {
        if (i >= 0 && i < a.length) relay(a, i);
    }

    static void relay(int[] a, int i) { put(a, i); }
    static void put(int[] a, int i) { a[i] = 42; }

    // Retain 2*i - a.length through a helper with no arithmetic of its own.
    public static void scaled(int[] a, int i) {
        if (i >= 0 && i < a.length / 2) forwardOdd(a, i);
    }

    static void forwardOdd(int[] a, int i) { odd(a, i); }
    static void odd(int[] a, int i) { a[2 * i + 1] = 42; }

    // Two sites, one safe and the other out of bounds. Inspect the context report.
    public static void mixed(int[] a) {
        if (a.length > 0) {
            read(a, 0);
            read(a, a.length);
        }
    }

    static int read(int[] a, int i) { return a[i]; }

    // The two calls to path() differ exactly three sites back inside half().
    public static void depth() {
        int[] shortArray = new int[1];
        int[] longArray = new int[6];
        shortArray[path(0)] = 42;
        longArray[path(10)] = 42;
    }

    static int path(int x) { return middle(x); }
    static int middle(int x) { return half(x); }
    static int half(int x) { return x / 2; }

    // Return relations matter even though the concrete length is unknown.
    public static void fromLast(int[] a) {
        if (a.length > 0) a[last(a)] = 42;
    }

    static int last(int[] a) { return a.length - 1; }

    public static void fromChoice(int[] a, boolean first) {
        if (a.length > 0) a[choose(a, first)] = 42;
    }

    static int choose(int[] a, boolean first) {
        if (first) return 0;
        return a.length - 1;
    }

    public static void fromArray(int n) {
        if (n > 0) {
            int[] a = create(n);
            a[n - 1] = 42;
        }
    }

    static int[] create(int n) { return new int[n]; }

    public static void requireThenRead(int[] a, int i) {
        requireValid(a, i);
        a[i] = 42;
    }

    static void requireValid(int[] a, int i) {
        if (i < 0 || i >= a.length) throw new IllegalArgumentException();
    }

    public static void increment(int[] a, int i) {
        if (i >= 0 && i < a.length - 1) {
            i = inc(i);
            a[i] = 42;
        }
    }

    static int inc(int i) { i++; return i; }

    public static void loop(int[] a) {
        int i = 0;
        while (i < a.length) {
            a[i] = 42;
            i = inc(i);
        }
    }

    // A callee cannot rebind the caller's reference or integer local.
    public static void passByValue(int[] a, int i) {
        reset(a, i);
        a[i] = 42;
    }

    static void reset(int[] a, int i) {
        a = new int[1];
        i = 0;
        a[i] = 42;
    }

    public static void repeated(int[] a, int i) { same(a, i, i); }

    static void same(int[] a, int i, int j) {
        if (i != j) a[-1] = 42;
    }

    public static void recursion(int[] a) { walk(a, 0); }

    static void walk(int[] a, int i) {
        if (i < a.length) {
            a[i] = 42;
            walk(a, i + 1);
        }
    }

    public static void mutual(int[] a, int n) {
        if (a.length > 0 && n >= 0) a[even(n)] = 42;
    }

    static int even(int n) { return n <= 0 ? 0 : other(n - 1); }
    static int other(int n) { return n <= 0 ? 0 : even(n - 1); }

    // The sixth invocation must not disappear when the context is truncated.
    public static void deepBug(int[] a) { descend(a, 0); }

    static void descend(int[] a, int n) {
        if (n < 5) descend(a, n + 1);
        else a[a.length] = 42;
    }

    public static void afterThrow(int[] a) {
        fail();
        a[-1] = 42;
    }

    static void fail() { throw new AssertionError(); }

    public static void library(int[] a) { a[Math.abs(a.length)] = 42; }

    // An access that returned normally certifies its own index, not a different array.
    static int checkedLoad(int[] a, int i) { return a[i]; }
    static void checkedStore(int[] a, int i) { a[i] = 42; }

    public static void afterRead(int[] a, int i) {
        checkedLoad(a, i);
        a[i] = 42;
    }

    public static void otherArray(int[] a, int[] b, int i) {
        checkedLoad(a, i);
        b[i] = 42;
    }

    public static void afterFailingStore(int[] a) {
        checkedStore(a, -1);
        a[0] = 42;
    }

    // A direct predicate test needs the constraints of the true return only.
    static boolean valid(int[] a, int i) { return i >= 0 && i < a.length; }
    static boolean offByOne(int[] a, int i) { return i >= 0 && i <= a.length; }

    public static void predicate(int[] a, int i) {
        if (valid(a, i)) a[i] = 42;
    }

    public static void wrongCheck(int[] a, int i) {
        if (offByOne(a, i)) a[i] = 42;
    }

    static int min(int x, int y) { return x < y ? x : y; }
    static int max(int x, int y) { return x >= y ? x : y; }

    public static void clamp(int[] a, int i) {
        if (a.length > 0) a[max(0, min(a.length - 1, i))] = 42;
    }

    // The parameter is updated at a loop head. Its final lower bound is not a
    // valid lower bound on the original argument (e.g. i = -1).
    static void raise(int i) { while (i < 10) i++; }

    public static void changedParam(int[] a, int i) {
        raise(i);
        if (i < a.length) a[i] = 42;
    }

    public static void wrapped(int[] a, int i) {
        if (i >= 0) {
            int j = inc(i);
            if (j < a.length) a[j] = 42;
        }
    }

    public static void mixedTargets(int[] a, PossiblyNative object) {
        if (a.length > 0) a[object.index()] = 42;
    }

    public static void nonreturning(int[] a) {
        forever();
        a[-1] = 42;
    }

    static void forever() { forever(); }

    // Although Base is overridable, this call receives exactly a new Base.
    public static void knownReceiver(int[] a) {
        Base b = new Base();
        if (a.length > 0) a[b.index(a)] = 42;
    }

    public static void dispatch(int[] a, Picker p) {
        if (a.length > 0) a[p.pick(a)] = 42;
    }

    public static void unsafeDispatch(int[] a, Base b) {
        if (a.length > 0) a[b.index(a)] = 42;
    }

    public static void constructor(int[] a) {
        if (a.length > 0) new First(a);
    }
}

interface Picker {
    int pick(int[] a);
}

class First implements Picker {
    First(int[] a) { a[0] = 42; }
    public int pick(int[] a) { return 0; }
}

class Last implements Picker {
    public int pick(int[] a) { return a.length - 1; }
}

class Base {
    int index(int[] a) { return 0; }
}

class PastEnd extends Base {
    @Override int index(int[] a) { return a.length; }
}

class PossiblyNative {
    int index() { return 0; }
}

class NativeVersion extends PossiblyNative {
    @Override native int index();
}
