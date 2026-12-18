/**
 * 单方法数组越界分析的对照样例。a 非空引用，允许长度为 0。
 * x、y、z 是独立的任意 int。每个方法只使用其中一部分参数。
 * 注释中的反例按 n = a.length 说明，未注明的输入可取 0。
 */
public class BoundsDesign {

    // 常规正向循环。
    public static void linear(int[] a, int x, int y, int z) {
        int n = a.length;
        for (int i = 0; i < n; i++) a[i] = 7;
    }

    // 越界。任意 n 都会最终访问 a[n]。
    public static void onePast(int[] a, int x, int y, int z) {
        int n = a.length;
        for (int i = 0; i <= n; i++) a[i] = 7;
    }

    // n = 0 时 i 从 -1 开始，循环体不执行。
    public static void reverse(int[] a, int x, int y, int z) {
        int n = a.length;
        for (int i = n - 1; i >= 0; i--) a[i] = 7;
    }

    // 使用旧 i。注意 Tai-e 为下标生成的临时变量。
    public static void post(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 0;
        while (i < n) a[i++] = 7;
    }

    // 越界。n = 1 时访问 a[1]。
    public static void pre(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 0;
        while (i < n) a[++i] = 7;
    }

    // 循环头满足 j - 2i = -2。
    public static void fixed(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 1, j = 0;
        while (i <= (n - 1) / 2) {
            i++;
            j += 2;
            a[j] = 7;
        }
    }

    // 越界。n = 4 时先写 a[2]，再写 a[4]。
    public static void startZero(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 0, j = 0;
        while (i <= (n - 1) / 2) {
            i++;
            j += 2;
            a[j] = 7;
        }
    }

    // 分支步长不同，j - 2i 的上界保持为 -2。
    public static void branch(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 1, j = 0;
        while (i <= (n - 1) / 2) {
            i++;
            if (i < x) j += 2;
            else j++;
            a[j] = 7;
        }
    }

    // 某条路径重置 j，仍保持 j - 2i <= -2。
    public static void reset(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 1, j = 0;
        while (i <= (n - 1) / 2) {
            i++;
            if (i < x) j += 2;
            else j = 0;
            a[j] = 7;
        }
    }

    // 越界。n = 5，x = 2 时第一次经 continue 回到循环头，第二次写 a[6]。
    public static void skip(int[] a, int x, int y, int z) {
        int n = a.length;
        int i = 1, j = 0;
        while (i <= (n - 1) / 2) {
            i++;
            if (i == x) {
                j += 4;
                continue;
            }
            j += 2;
            a[j] = 7;
        }
    }

    // 严格不等式整数化后为 2i - n <= -2。
    public static void odd(int[] a, int x, int y, int z) {
        int n = a.length;
        for (int i = 0; i < n / 2; i++) a[2 * i + 1] = 7;
    }

    // 越界。n = 2 时访问 a[2]。
    public static void oneMore(int[] a, int x, int y, int z) {
        int n = a.length;
        for (int i = 0; i < n / 2; i++) a[2 * i + 2] = 7;
    }

    // 越界。n = x = 0 时 Java 的 (-1) / 2 为 0。
    public static void empty(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x <= (n - 1) / 2) a[2 * x] = 7;
    }

    public static void nonEmpty(int[] a, int x, int y, int z) {
        int n = a.length;
        if (n >= 1 && x >= 0 && x <= (n - 1) / 2) a[2 * x] = 7;
    }

    // 越界。x = Integer.MAX_VALUE 时 x + 1 回绕成负数。
    public static void overflow(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x + 1 < n) a[x + 1] = 7;
    }

    public static void guarded(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x < n - 1) a[x + 1] = 7;
    }

    // y - 2z <= -1 要先传给 2y - 4z <= -2，才能接通 x 和 n。
    public static void chain(int[] a, int x, int y, int z) {
        int n = a.length;
        if (z >= 0 && z <= n / 4 && y >= 0 && y < 2 * z
                && x >= 0 && x <= 2 * y + 1) a[x] = 7;
    }

    // 越界。n = 4，x = 4，y = z = 1。
    public static void chainBad(int[] a, int x, int y, int z) {
        int n = a.length;
        if (z >= 0 && z <= n / 4 && y >= 0 && y < 2 * z
                && x >= 0 && x <= 2 * y + 2) a[x] = 7;
    }

    // 表达式需要 2x，步长提示引入 2i，比例传播把 i < x 转成 2i - 2x <= -2。
    public static void twoHops(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x <= n / 2) {
            int j = 0;
            for (int i = 0; i < x; i++, j += 2) a[j + 1] = 7;
        }
    }

    // 越界。n = 2，x = 1 时访问 a[2]。
    public static void twoHopsBad(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x <= n / 2) {
            int j = 0;
            for (int i = 0; i < x; i++, j += 2) a[j + 2] = 7;
        }
    }

    // 步长分别是 2、3。循环头满足 2j = 3i。
    public static void coprime(int[] a, int x, int y, int z) {
        int n = a.length;
        if (n >= 3) {
            int i = 0, j = 0;
            while (i <= (n - 3) / 3) {
                a[2 * j + 2] = 7;
                i += 2;
                j += 3;
            }
        }
    }

    // 要保留 x + y - n 的上界。
    public static void threeVars(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x < n && y >= 0 && y < n - x) a[x + y] = 7;
    }

    // x 和 n 都是偶数，x < n 能推出 x + 1 < n。
    public static void parity(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && x < n && x % 2 == 0 && n % 2 == 0) a[x + 1] = 7;
    }

    // 同时检查读取和写入。循环头有 0 <= j <= i。
    public static void copy(int[] a, int x, int y, int z) {
        int n = a.length;
        int j = 0;
        for (int i = 0; i < n; i++) {
            if (i != x) a[j++] = a[i];
        }
    }

    // 另一种三变量写法。
    public static void sum(int[] a, int x, int y, int z) {
        int n = a.length;
        if (x >= 0 && y >= 0 && x < n && y < n && x <= n - 1 - y) a[x + y] = 7;
    }
}
