package indi.somebottle.volkeep;

/** Plain-JVM checks for the timer smoothing logic (run with javac/java, no Android needed). */
public class TimerEstimatorTest {
    private static void eq(String what, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(what + ": expected " + expected + " but was " + actual);
        }
        System.out.println("PASS " + what + " -> " + actual);
    }

    public static void main(String[] args) {
        TimerEstimator t = new TimerEstimator();
        long t0 = 10_000L;
        // Persisted samples look like N*60000+1: seconds are always 00.
        eq("initial raw 8 min", 480_001L, t.onSample(480_001, t0, true));
        eq("+1s live estimate", 481_001L, t.onSample(480_001, t0 + 1_000, true));
        eq("+2.4s live estimate", 482_401L, t.onSample(480_001, t0 + 2_400, true));
        // Next AudioService save arrives ~60s later and wins over the estimate.
        eq("next persisted sample snaps forward", 540_001L, t.onSample(540_001, t0 + 60_400, true));
        eq("continue ticking after save", 541_401L, t.onSample(540_001, t0 + 61_800, true));
        // Playback stops: freeze the estimate; don't keep counting.
        eq("paused freezes", 541_401L, t.onSample(540_001, t0 + 62_800, false));
        eq("still frozen", 541_401L, t.onSample(540_001, t0 + 65_800, false));
        // Resume active: continue from frozen display, but never run away if the
        // system stops persisting (cap = raw + 65s).
        eq("resumed ticking from frozen", 542_401L, t.onSample(540_001, t0 + 66_800, true));
        long shown = 0;
        for (int i = 1; i <= 70; i++) {
            shown = t.onSample(540_001, t0 + 66_800 + i * 1_000L, true);
        }
        eq("cap at raw+65s", 605_001L, shown);
        // A system reset (after auto-confirm) snaps to 1 ms.
        eq("system reset to 1ms", 1L, t.onSample(1, t0 + 200_000, true));
        eq("counts again from reset", 1_001L, t.onSample(1, t0 + 201_000, true));
        // App pause: onResume must not add the time spent paused.
        t = new TimerEstimator();
        t.onSample(120_001, 1_000L, true);
        t.onSample(120_001, 2_000L, true);
        t.onResume(32_000L);
        eq("no pause jump after onResume (only +0.4s)", 121_401L, t.onSample(120_001, 32_400L, true));
        // Never display more than the 19h limit.
        t = new TimerEstimator();
        t.onSample(68_399_999, 1_000L, true);
        eq("clamp at 19h", 68_400_000L, t.onSample(68_399_999, 2_000L, true));
        // Unreadable setting resets smoothly.
        eq("unreadable -> -1", -1L, t.onSample(-1, 3_000L, true));
        // Formatting: omit zero trailing units instead of showing a permanent 0 秒.
        eq("format raw 8min", "8 分", TimerEstimator.formatDuration(480_001L));
        eq("format 8min1s", "8 分 1 秒", TimerEstimator.formatDuration(481_001L));
        eq("format 1h exactly", "1 小时", TimerEstimator.formatDuration(3_600_001L));
        eq("format 1h0m1s", "1 小时 0 分 1 秒", TimerEstimator.formatDuration(3_601_001L));
        eq("format 19h", "19 小时", TimerEstimator.formatDuration(68_400_000L));
        eq("format 1ms", "0 秒", TimerEstimator.formatDuration(1L));
        System.out.println("ALL TIMER TESTS PASSED");
    }
}
