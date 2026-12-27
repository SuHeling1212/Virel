import java.util.Arrays;

class StepOracle {
    static long step(long x, int n) {
        for (int i = 0; i < n; ++i)
            x = (x % 2 == 0 ? x * 17 + i + 3 : x * 7 + i + 11) % 65521;
        return x;
    }
    static volatile long sink;
    public static void main(String[] cases) {
        for (String pair : cases) {
            String[] input = pair.split(",");
            System.out.println(step(Long.parseLong(input[0]), Integer.parseInt(input[1])));
        }
        for (int i = 0; i < 200; i++) sink = step(i, 10000);
        long[] times = new long[11];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            sink = step(101, 10000);
            times[i] = System.nanoTime() - start;
        }
        Arrays.sort(times);
        System.out.println(sink);
        System.out.println(times[5]);
        System.out.println(times[10]);
    }
}
