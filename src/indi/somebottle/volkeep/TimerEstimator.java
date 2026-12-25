package indi.somebottle.volkeep;

/**
 * Smooths the Bluetooth safe-listening timer for display.
 *
 * AudioService keeps mMusicActiveMsBt in memory and only writes it to
 * Settings.Secure ("unsafe_volume_music_active_ms_bt") from onCheckMusicActive(),
 * which runs about once per minute. Each persisted sample is therefore roughly
 * N * 60000 + 1 ms, so formatting the raw value directly makes the seconds look
 * frozen at 00. Between two persisted samples we add the locally measured time
 * while playback is actually accumulating (Bluetooth A2DP + music active +
 * volume above the safe index), limited to one 60 s persistence window + margin.
 *
 * This is a display estimate only; the persisted system value always wins when
 * it changes, and the estimate freezes/snaps back to it on pauses and resets.
 * Pure Java so it can be unit-tested without Android.
 */
final class TimerEstimator {
    /** AudioService checks every 60 s; allow a little scheduling jitter. */
    static final long MAX_EXTRAPOLATION_MS = 65_000L;
    /** ro.config.hw.security_test on this phone: 68,400,000 ms = 19 h. */
    static final long MAX_TIMER_MS = 68_400_000L;
    /** Do not attribute a huge frame gap to playback (app pause/jank). */
    private static final long MAX_FRAME_GAP_MS = 5_000L;

    private int mRawMs = -1;
    private long mShownMs = -1L;
    private long mLastElapsedMs = -1L;

    /**
     * Feed one UI refresh.
     *
     * @param rawMs persisted timer in ms, or negative if unreadable
     * @param elapsedMs SystemClock.elapsedRealtime()
     * @param accumulating true only while Bluetooth A2DP music is playing above the safe volume
     * @return smoothed timer in ms to display, or -1 if unknown
     */
    long onSample(int rawMs, long elapsedMs, boolean accumulating) {
        if (rawMs < 0) {
            mRawMs = -1;
            mShownMs = -1L;
            mLastElapsedMs = elapsedMs;
            return -1L;
        }
        if (mRawMs != rawMs || mShownMs < 0L) {
            // First sample, a normal once-per-minute save, or a system reset to 0/1.
            mRawMs = rawMs;
            mShownMs = rawMs;
        } else if (accumulating && mLastElapsedMs >= 0L) {
            long delta = elapsedMs - mLastElapsedMs;
            if (delta > 0L && delta <= MAX_FRAME_GAP_MS) {
                long cap = Math.min(MAX_TIMER_MS, (long) rawMs + MAX_EXTRAPOLATION_MS);
                if (mShownMs < cap) {
                    mShownMs = Math.min(cap, mShownMs + delta);
                }
            }
        }
        mLastElapsedMs = elapsedMs;
        return Math.min(Math.max(mShownMs, (long) rawMs), MAX_TIMER_MS);
    }

    /**
     * Re-anchor the frame clock after onResume so time spent with the UI paused
     * is never counted as fresh accumulation. The displayed estimate is kept
     * until the next persisted sample arrives.
     */
    void onResume(long elapsedMs) {
        mLastElapsedMs = elapsedMs;
    }

    /** Human-readable duration without a misleading trailing "0 秒". */
    static String formatDuration(long millis) {
        long totalSec = Math.max(0L, millis / 1000L);
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        if (h > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append(h).append(" 小时");
            if (m > 0 || s > 0) {
                sb.append(' ').append(m).append(" 分");
            }
            if (s > 0) {
                sb.append(' ').append(s).append(" 秒");
            }
            return sb.toString();
        }
        if (m > 0) {
            return s > 0 ? (m + " 分 " + s + " 秒") : (m + " 分");
        }
        return s + " 秒";
    }
}
