/** Compare reference fields and call targets under the same numeric engine. */
public class PointerCases {
    public static void viaField() {
        A a = new A();
        a.buffer = new IntQueue(10);
        a.push(42);
    }

    public static void overflow() {
        A a = new A();
        a.buffer = new IntQueue(1);
        a.push(10);
        a.push(20);
    }

    public static void replace() {
        A a = new A();
        a.buffer = new IntQueue(0);
        a.buffer = new IntQueue(3);
        a.push(1);
    }

    public static void chain(int n) {
        if (n < 2) return;
        Holder h = new Holder();
        h.box = new A();
        h.box.buffer = new IntQueue(n);
        h.box.push(1);
        h.box.buffer.data[h.box.buffer.tail] = 2;
    }

    public static void drain(int n) {
        if (n < 0) return;
        A a = wrap(new IntQueue(n));
        while (a.buffer.tail < a.buffer.data.length) a.push(1);
        while (a.buffer.head < a.buffer.tail) a.buffer.take();
    }

    public static void alias() {
        A a = new A();
        a.buffer = new IntQueue(1);
        IntQueue copy = a.buffer;
        a.push(1);
        copy.data[copy.tail] = 2;
    }

    static A wrap(IntQueue q) {
        A a = new A();
        a.buffer = q;
        return a;
    }

    public static void factory(int n) {
        if (n < 1) return;
        A a = wrap(new IntQueue(n));
        a.buffer.tail = n - 1;
        a.push(2);
    }

    static A root;
    static void install(IntQueue q) { root = wrap(q); }

    public static void throughStatic() {
        install(new IntQueue(4));
        root.push(3);
        root.buffer.data[root.buffer.tail] = 4;
    }

    public static void multi(boolean flag) {
        A a = new A();
        IntQueue left = new IntQueue(1);
        IntQueue right = new IntQueue(2);
        a.buffer = flag ? left : right;
        a.push(4);
        left.data[left.tail] = 5;
    }

    public static void weakReference(boolean flag) {
        A a = new A();
        A b = new A();
        a.buffer = new IntQueue(1);
        b.buffer = new IntQueue(1);
        A chosen = flag ? a : b;
        chosen.buffer = new IntQueue(0);
        a.push(7);
    }

    static void bind(A a, IntQueue q) { a.buffer = q; }

    public static void externalAlias(A a, A b) {
        a.buffer = new IntQueue(1);
        bind(b, new IntQueue(0));
        a.push(2);
    }

    static IntQueue allocate(int n) { return new IntQueue(n); }

    public static void repeated() {
        IntQueue old = allocate(1);
        old.tail = 1;
        IntQueue recent = allocate(1);
        recent.data[recent.tail] = 1;
        old.data[old.tail] = 2;
    }

    // The first two objects share one summarized site. Their tails may differ.
    public static void differentInstances() {
        IntQueue x = allocate(1);
        x.tail = 1;
        IntQueue y = allocate(1);
        allocate(1);
        if (x.tail != y.tail) y.data[x.tail] = 3;
    }

    public static void opaque() {
        A a = new A();
        a.buffer = new IntQueue(10);
        mutate(a);
        a.push(4);
    }
    static native void mutate(A a);

    public static void arrayElement() {
        IntQueue q = new IntQueue(1);
        IntQueue[] refs = new IntQueue[1];
        refs[0] = q;
        refs[0].advance();
        q.data[q.tail] = 4;
    }

    public static void selected() {
        Holder h = new Holder();
        h.picker = new SlotPicker();
        int[] data = new int[1];
        data[h.picker.index(data)] = 4;
    }

    public static void mixed(boolean flag) {
        Holder h = new Holder();
        h.picker = flag ? new SlotPicker() : new EndPicker();
        int[] data = new int[1];
        data[h.picker.index(data)] = 4;
    }

    public static void rebindArray() {
        A a = wrap(new IntQueue(2));
        int[] original = a.buffer.data;
        a.buffer.resize(1);
        original[1] = 7;
        a.buffer.data[1] = 8;
    }
}

class A {
    IntQueue buffer;
    void push(int x) { buffer.put(x); }
}

class Holder {
    A box;
    SlotPicker picker;
}

class SlotPicker {
    int index(int[] data) { return 0; }
}

class EndPicker extends SlotPicker {
    @Override int index(int[] data) { return data.length; }
}
