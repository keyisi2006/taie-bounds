/** Stage 2 summaries. The negative cases have JVM witnesses in JavaRegression. */
public class JavaCases {
    enum Color { RED, GREEN, BLUE;
        static final Color ALIAS = RED;
    }

    static final int[] fixed = new int[4];
    static final int[] literal = {10, 20, 30};
    static final int[] counts = new int[Color.values().length];
    static final Color[] colors = Color.values();
    static final int[] dynamic = new int[Integer.getInteger("javaCases.size", 1)];
    static final int[] choice;
    static int[] mutable = new int[3];
    static {
        if (Boolean.getBoolean("javaCases.big")) choice = new int[4];
        else choice = new int[1];
    }

    static void byOrdinal(Color c) { counts[c.ordinal()]++; }
    static void tooShort(Color c) {
        int[] a = new int[Color.values().length - 1];
        a[c.ordinal()] = 1;
    }
    static Color last() { return colors[2]; }
    static void onePast() { counts[3] = 1; }
    static void afterCall() {
        System.nanoTime();
        fixed[3] = 1;
    }
    static int afterCatch() {
        try { System.nanoTime(); }
        catch (RuntimeException ignored) {}
        return literal[2];
    }
    static void variableLength() { dynamic[1] = 1; }
    static void twoStores() { choice[1] = 1; }
    static void mutableField() {
        mutable = new int[0];
        mutable[0] = 1;
    }

    static class Other {
        static Other[] values() { return new Other[1]; }
        int ordinal() { return 1; }
    }
    static void fakeEnum() {
        int[] a = new int[Other.values().length];
        a[new Other().ordinal()] = 1;
    }

    static void halt(int[] a) {
        if (a.length == 0) System.exit(2);
        a[0] = 1;
    }
    static void exit(int code) {}
    static void fakeExit(int[] a) {
        if (a.length == 0) exit(2);
        a[0] = 1;
    }

    static void forward(int[] a, int i, int delta) {
        if (i >= 0 && i < a.length - 1 && delta >= 0 && delta <= 1)
            a[i + delta] = 1;
    }
    static void inPlace(int[] a, int i, int delta) {
        if (i >= 0 && i < a.length - 1 && delta >= 0 && delta <= 1) {
            i += delta;
            a[i] = 1;
        }
    }
    static void reverse(int[] a, int i) {
        if (i >= 0 && i < a.length) a[a.length - 1 - i] = 1;
    }
    static void reverseBad(int[] a, int i) {
        if (i >= 0 && i < a.length) a[a.length - i] = 1;
    }
    static void addWrap(int[] a, int i, int j) {
        if (i >= 0 && j >= 0) {
            int k = i + j;
            if (k < a.length) a[k] = 1;
        }
    }
    static void subWrap(int[] a, int i, int j) {
        if (i >= 0 && j < 0) {
            int k = i - j;
            if (k < a.length) a[k] = 1;
        }
    }
    static int select(Color c) {
        return switch (c) {
            case RED -> 1;
            case GREEN -> 2;
            case BLUE -> 3;
        };
    }
}
