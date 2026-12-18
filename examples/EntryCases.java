/** main and alternative library entry points. */
public class EntryCases {
    public static void main(String[] args) {
        write(new int[1], 0);
    }

    public static void write(int[] a, int i) { a[i] = 1; }

    public static void other(int[] a) { a[a.length] = 2; }
}
