import java.util.function.IntToLongFunction;

class HostBench {
    static long gcdBatch(int n) {
        long total = 0;
        for (int i = 1; i <= n; i++) {
            long a = i * 37L + 17, b = i * 13L + 51;
            while (b != 0) {
                long t = a % b;
                a = b;
                b = t;
            }
            total += a;
        }
        return total;
    }

    static long primes(int n) {
        long count = 0;
        for (int i = 2; i <= n; i++) {
            int d = 2;
            while (d * d <= i && i % d != 0) d++;
            if (d * d > i) count++;
        }
        return count;
    }

    static long sieve(int n) {
        long[] marks = new long[n + 1];
        long count = 0;
        for (int i = 2; i <= n; i++) {
            if (marks[i] != 0) continue;
            count++;
            for (int j = i * i; j <= n; j += i) marks[j] = 1;
        }
        return count;
    }

    static long fib(int n) {
        return n < 2 ? n : fib(n - 1) + fib(n - 2);
    }

    static long sortKeys(int n) {
        long[] data = new long[96];
        for (int i = 0; i < n; i++) {
            long key = (i * 73L + 29) % 101;
            int j = i;
            while (j > 0 && data[j - 1] > key) {
                data[j] = data[j - 1];
                j--;
            }
            data[j] = key;
        }
        long s = 0;
        for (int i = 0; i < n; i++) s += data[i] * (i + 1);
        return s;
    }

    static class Vec { long x = 1, y = 2; }

    static long objects(int n) {
        Vec p = new Vec();
        for (int i = 0; i < n; i++) {
            p.x = (p.x + p.y + i) % 997;
            p.y = (p.x * 3 + p.y) % 991;
        }
        return p.x * 1000 + p.y;
    }

    static long gray(int n) {
        long s = 0;
        for (int i = 0; i < n; i++) {
            long r = (i * 37 + 13) % 256, g = (i * 53 + 17) % 256, b = (i * 7 + 11) % 256;
            s += (77 * r + 150 * g + 29 * b) >> 8;
        }
        return s;
    }

    static long motion(int n) {
        long[] a = new long[256], b = new long[256];
        for (int i = 0; i < n; i++) {
            a[i] = (i * 37 + 13) % 256;
            b[i] = (i * 41 + 29) % 256;
        }
        long s = 0;
        for (int i = 0; i < n; i++) {
            long d = a[i] - b[i];
            if (d > 24 || d < -24) s++;
        }
        return s;
    }

    static long blur(int n) {
        long[] a = new long[256];
        for (int i = 0; i < n; i++) a[i] = (i * 37 + 13) % 256;
        long s = 0;
        for (int i = 1; i + 1 < n; i++)
            if (i % 16 != 0 && i % 16 != 15) s += (a[i-1] + 2*a[i] + a[i+1]) >> 2;
        return s;
    }

    static volatile int input;

    public static void main(String[] args) {
        int warmup = Integer.parseInt(args[0]), samples = Integer.parseInt(args[1]);
        for (int k = 2; k < args.length; k += 3) {
            String name = args[k];
            input = Integer.parseInt(args[k + 1]);
            long expected = Long.parseLong(args[k + 2]);
            IntToLongFunction fn = switch (name) {
                case "gcdBatch" -> HostBench::gcdBatch;
                case "primes" -> HostBench::primes;
                case "sieve" -> HostBench::sieve;
                case "fib" -> HostBench::fib;
                case "sortKeys" -> HostBench::sortKeys;
                case "objects" -> HostBench::objects;
                case "gray" -> HostBench::gray;
                case "motion" -> HostBench::motion;
                case "blur" -> HostBench::blur;
                default -> throw new IllegalArgumentException(name);
            };
            for (int i = -warmup; i < samples; i++) {
                long start = System.nanoTime();
                long result = fn.applyAsLong(input);
                long elapsed = System.nanoTime() - start;
                if (result != expected) throw new AssertionError(name + " returned " + result);
                if (i >= 0) System.out.println(name + " " + elapsed);
            }
        }
    }
}
