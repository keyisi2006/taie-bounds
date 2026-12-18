/** Each trigger initializes a different class, so the order of the three
 * failing calls is immaterial. The JVM runs the initializer only once. */
class InitChecks {
    static int[] storage;
    static int next;

    static void triggerCall() {
        storage = new int[1];
        next = 0;
        OnCall.touch();
        storage[next] = 1;
    }

    static void triggerRead() {
        storage = new int[1];
        next = 0;
        int ignored = OnRead.val;
        storage[next] = 1;
    }

    static void triggerNew() {
        storage = new int[1];
        next = 0;
        new OnNew();
        storage[next] = 1;
    }

    static void repeated() {
        OnRead.val = 0;
        storage = new int[1];
        next = 0;
        int ignored = OnRead.val; // Already initialized on every path.
        storage[next] = 1;
    }
}

class OnCall {
    static { InitChecks.next = 1; }
    static void touch() {}
}

class OnRead {
    static { InitChecks.next = 1; }
    static int val;
}

class OnNew {
    static { InitChecks.next = 1; }
}
