/** main and alternative library entry points. */
public class EntryCases {
    public static void main(String[] args) {
        write(new int[1], 0);
    }

    public static void write(int[] a, int i) { a[i] = 1; }

    public static void other(int[] a) { a[a.length] = 2; }

    // Both overloads are roots when EntryCases.other is selected. The
    // method then has a context even though this access cannot execute.
    public static void other(int[] a, int i) {
        if (i < 0 && i >= 0) a[i] = 3;
    }
}
