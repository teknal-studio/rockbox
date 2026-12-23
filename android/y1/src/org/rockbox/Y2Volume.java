package org.rockbox;

/** Y2 player positions, independent of Android's stream resolution. */
final class Y2Volume {
    static int step(int n, int delta) {
        return Math.max(0, Math.min(20, n + delta));
    }

    static int floorPosition(int index, int max) {
        return max <= 0 ? 0 : step(0, 20 * index / max);
    }

    static int index(int n, int max) {
        return max <= 0 ? 0 : (n * max + 19) / 20;
    }

    static int nativeValue(int n) {
        return -99 + (99 * n + 10) / 20;
    }

    static int fromTenths(int value) {
        return ((Math.max(-990, Math.min(0, value)) + 990) * 20 + 495) / 990;
    }

    static float gain(int n, int max) {
        return gain(n, max, index(n, max));
    }

    // External and route changes can leave the stream above the ceiling index.
    static float gain(int n, int max, int backing) {
        return backing <= 0 || max <= 0 ? 0 : Math.min(1f, n * max / (20f * backing));
    }

    public static void main(String[] args) {
        if ("walk".equals(args[0])) {
            int n = 0;
            System.out.println(n);
            for (int i = 0; i < 42; i++) {
                n = step(n, i > 0 && i <= 21 ? 1 : -1);
                System.out.println(n);
            }
        } else {
            int max = Integer.parseInt(args[0]);
            for (int n = 0; n <= 20; n++) {
                int i = index(n, max);
                System.out.println(i + " " + fromTenths(10 * nativeValue(n))
                        + " " + floorPosition(i, max) + " " + gain(n, max));
            }
        }
    }
}
