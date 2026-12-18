/** Mutable state across constructors, calls and aliases. */
public class FieldCases {
    public static void session(int n) {
        if (n < 2) return;
        IntQueue q = new IntQueue(n);
        q.put(3);
        IntQueue alias = q;
        alias.put(5);
        q.take();
        alias.take();
    }

    public static void drain(int n) {
        if (n < 0) return;
        IntQueue q = new IntQueue(n);
        while (q.tail < q.data.length) q.put(7);
        while (q.head < q.tail) q.take();
    }

    public static void overflow() {
        IntQueue q = new IntQueue(1);
        q.put(1);
        q.put(2);
    }

    public static void independent() {
        IntQueue a = new IntQueue(1);
        IntQueue b = new IntQueue(2);
        a.advance();
        b.data[b.tail] = 1;
        a.data[a.tail] = 1;
    }

    public static void wrap(int n) {
        if (n > 0) {
            IntQueue q = new IntQueue(n);
            q.tail = n - 1;
            q.circular(2);
            q.circular(3);
        }
    }

    public static void external(IntQueue q) {
        if (q.tail >= 0 && q.tail < q.data.length) q.data[q.tail++] = 42;
    }

    public static void afterAlias() {
        IntQueue a = new IntQueue(1);
        IntQueue b = a;
        advanceVia(b);
        a.data[a.tail] = 1;
    }

    static void advanceVia(IntQueue q) { q.advance(); }

    public static void parameter(IntQueue q, IntQueue r) {
        q.tail = 0;
        r.tail = 10;
        if (q.data.length > 0) q.data[q.tail] = 1;
    }

    public static void factory(int n) {
        if (n < 1 || n > 1000) return;
        IntQueue q = paired(n);
        q.data[2 * q.tail + 1] = 1;
    }

    // A pair occupies two consecutive slots. Select the final pair.
    static IntQueue paired(int n) {
        int pairs = n + 1;
        IntQueue q = new IntQueue(2 * pairs);
        q.tail = pairs - 1;
        return q;
    }

    public static void opaque(IntQueue q) {
        q.tail = 0;
        q.data = new int[1];
        viaNative(q);
        q.data[q.tail] = 1;
    }

    static void viaNative(IntQueue q) { mutate(q); }
    static native void mutate(IntQueue q);

    public static void resize() {
        IntQueue q = new IntQueue(2);
        int[] original = q.data;
        q.resize(1);
        original[1] = 8;
        q.data[1] = 8;
    }

    public static void joined(boolean flag) {
        IntQueue a = new IntQueue(1);
        IntQueue b = new IntQueue(1);
        IntQueue chosen = flag ? a : b;
        chosen.tail = 1;
        a.data[a.tail] = 7;
    }

    public static void throughHelper(IntQueue q, IntQueue r) {
        q.tail = 0;
        q.data = new int[1];
        poison(r);
        q.data[q.tail] = 9;
    }

    static void poison(IntQueue q) { q.tail = -1; }

    public static void reuseSite() {
        IntQueue previous = new IntQueue(1);
        for (int i = 0; i < 2; ++i) {
            IntQueue current = new IntQueue(1);
            current.data[current.tail] = i;
            if (i > 0) previous.data[previous.tail] = i;
            current.tail = 1;
            previous = current;
        }
    }

    public static void reserve(int n) {
        if (n < 1) return;
        IntQueue q = new IntQueue(n);
        q.tail = n - 1;
        int index = q.reserveOne();
        q.data[index] = 8;
        q.data[q.tail] = 9;
    }

    public static void conditional(int n, boolean flag) {
        if (n < 2) return;
        IntQueue q = new IntQueue(n);
        if (flag) advanceVia(q);
        q.data[q.tail] = 7;
    }

    static int next;
    static int[] storage;
    static void init(int n) { next = 0; storage = new int[n]; }
    static void bump() { next++; }

    public static void global() {
        init(2);
        bump();
        storage[next] = 42;
        bump();
        storage[next] = 42;
    }
}

class IntQueue {
    int head, tail;
    int[] data;
    IntQueue(int n) { data = new int[n]; }
    void advance() { tail++; }
    int reserveOne() { return tail++; }
    void resize(int n) { data = new int[n]; }
    void put(int x) { data[tail] = x; advance(); }
    int take() { return data[head++]; }
    void circular(int x) {
        data[tail++] = x;
        if (tail == data.length) tail = 0;
    }
}
