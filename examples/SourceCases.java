class SourceCases {
    int[] data;

    int grouped(int i, int j) {
        if (data[i] > 0) data[j] = Math.min(data[j], data[i]);
        return data[i] + data[i];
    }

    void chain(int i, int j) {
        data[i] = data[j] = 7;
    }

    void split(int[] a, int[] b, int i) {
        data[i] = a[i] < 0
                ? b[i] : a[i + 1];
    }

    void compound(int[] a, int i) {
        a[i] += data[i];
        ++data[i];
        (a[i])--;
    }

    void nested(int[][] m, int[] a, int i) {
        m[a[i]][a[i + 1]] = a[a[i]];
    }

    void loop(int[] a, int i) {
        for (; i < a.length; a[i++]++) a[i] = 0;
    }

    void controls(int[] a, int i) {
        if (i > 0) {
            switch (a[i]) { case 1: break; }
            do { i++; } while (a[i] > 0);
            assert a[i] > 0;
            a[i] = 1;
        }
        if (i > 0)
            switch (a[i]) { case 1: break; }
    }

    void locks(Object[] locks, int i) {
        while (i > 0) {
            synchronized (locks[i]) { i--; }
        }
    }

    void enhanced(int[][] m, int i) {
        for (int j = 0; j < i; j++) {
            for (int x : m[i]) i += x;
        }
    }

    int multiline(int[] a, int i) {
        return a[
                i + 1];
    }

    void noise(int i) {
        String ignored = "data[5]";
        /* data[j] */ int[] a = new int[i];
        a[i] = data[i];
    }

    int over(int[] a) { return a[0]; } int over(long[] b) { return (int) b[1]; }

    static class Nested {
        int over(int[] a) {
			return a[2];
        }
    }

    static int sum(int x, int y) { return x + y; }

    static int arguments(int[] a) {
        return sum(
                a[0],
                a[1]);
    }

    static int[] generated() { return new int[]{1, 2}; }
}
