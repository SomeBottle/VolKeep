package indi.somebottle.volkeep;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;
import java.util.Locale;

/**
 * Rootless workaround for Huawei's Bluetooth "safe volume" watchdog.
 *
 * The phone counts how long Bluetooth music plays above the safe volume index.
 * When the counter passes ro.config.hw.security_test (68,400,000 ms on this unit),
 * AudioService silently pulls the volume back to the safe index. Raising it again
 * only shows a SystemUI confirmation dialog; answering YES calls
 * AudioManager.disableSafeMediaVolume(), which resets the counter and restores volume.
 *
 * This service remembers the user's chosen volume, notices the silent clamp, calls
 * setStreamVolume() to ask for the remembered level (which makes SystemUI show the
 * dialog), and clicks the dialog's positive button through the accessibility API.
 */
public class GuardService extends AccessibilityService {
    private static final String TAG = "VolKeep";
    static final String PREFS = "guard";
    static final String KEY_DESIRED = "desired_volume";
    /** Media volume steps 0..15 on ANG-AN00; mSafeMediaVolumeIndex=100 -> 10. */
    static final int SAFE_INDEX = 10;
    private static final long RESTORE_TIMEOUT_MS = 10_000L;
    private static final long USER_OVERRIDE_WINDOW_MS = 20_000L;
    private static final long POLL_MS = 1_000L;

    private AudioManager mAudio;
    private PowerManager mPower;
    private SharedPreferences mPrefs;
    private Handler mHandler;
    private boolean mReceiverRegistered;
    private int mDesired = -1;
    private int mLastSeen = -1;
    private boolean mRestoring;
    private int mRestoreTarget;
    private long mRestoreStart;
    private long mLastRestoredAt;

    private final BroadcastReceiver mVolumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) {
                return;
            }
            String action = intent.getAction();
            if ("android.media.VOLUME_CHANGED_ACTION".equals(action)) {
                int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                if (stream == AudioManager.STREAM_MUSIC) {
                    int value = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1);
                    onVolumeMaybeChanged(value, "broadcast");
                }
            } else if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
                // Route is changing; don't use the transitional value as a target.
                mLastSeen = -1;
            }
        }
    };

    private final Runnable mPoll = new Runnable() {
        @Override
        public void run() {
            int cur = -1;
            try {
                cur = mAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
            } catch (Throwable t) {
                Log.w(TAG, "getStreamVolume failed", t);
            }
            if (cur >= 0) {
                onVolumeMaybeChanged(cur, "poll");
            }
            if (mHandler != null) {
                mHandler.postDelayed(this, POLL_MS);
            }
        }
    };

    private final Runnable mRestoreWatch = new Runnable() {
        @Override
        public void run() {
            if (!mRestoring) {
                return;
            }
            scanForDialog("restore-watch");
            long elapsed = SystemClock.elapsedRealtime() - mRestoreStart;
            if (mRestoring && elapsed > RESTORE_TIMEOUT_MS) {
                int cur = mAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (cur >= mRestoreTarget) {
                    finishRestore(cur);
                } else {
                    mRestoring = false;
                    Log.w(TAG, "restore timed out; current=" + cur + " target=" + mRestoreTarget);
                }
            }
            if (mRestoring && mHandler != null) {
                mHandler.postDelayed(this, 250L);
            }
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        mAudio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        mPower = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mPrefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        mHandler = new Handler(Looper.getMainLooper());
        mDesired = mPrefs.getInt(KEY_DESIRED, -1);

        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            setServiceInfo(info);
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction("android.media.VOLUME_CHANGED_ACTION");
        filter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(mVolumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(mVolumeReceiver, filter);
        }
        mReceiverRegistered = true;

        int cur = mAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (mDesired < 0) {
            // First run: learn the level the user is currently using, don't change anything.
            setDesired(cur);
        }
        Log.i(TAG, "service connected; current=" + cur + " desired=" + mDesired
                + " safe=" + SAFE_INDEX + " btA2dp=" + isBluetoothA2dp()
                + " screenOn=" + isScreenOn());
        mHandler.postDelayed(mPoll, POLL_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg != null && "com.android.systemui".contentEquals(pkg)) {
            scanForDialog("event:" + AccessibilityEvent.eventTypeToString(event.getEventType()));
        }
    }

    @Override
    public void onInterrupt() {
        // Nothing to interrupt: clicks are synchronous and state is recoverable.
    }

    @Override
    public void onDestroy() {
        if (mHandler != null) {
            mHandler.removeCallbacksAndMessages(null);
        }
        if (mReceiverRegistered) {
            try {
                unregisterReceiver(mVolumeReceiver);
            } catch (Throwable ignored) {
            }
            mReceiverRegistered = false;
        }
        super.onDestroy();
        Log.i(TAG, "service destroyed");
    }

    private void setDesired(int value) {
        if (value < 0 || value > 15) {
            return;
        }
        if (mDesired != value) {
            mDesired = value;
            mPrefs.edit().putInt(KEY_DESIRED, value).apply();
            Log.i(TAG, "desired volume -> " + value);
        }
    }

    private boolean isScreenOn() {
        return mPower != null && mPower.isInteractive();
    }

    private boolean isBluetoothA2dp() {
        try {
            if (mAudio.isBluetoothA2dpOn()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            for (AudioDeviceInfo d : mAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void onVolumeMaybeChanged(int cur, String source) {
        if (mAudio == null || cur < 0) {
            return;
        }
        long now = SystemClock.elapsedRealtime();

        if (mRestoring) {
            if (cur >= mRestoreTarget) {
                finishRestore(cur);
                return;
            }
            if (cur < mRestoreTarget) {
                // Still at the safe cap while the dialog is pending.
                mLastSeen = cur;
                return;
            }
        }

        if (mDesired < 0) {
            setDesired(cur);
            mLastSeen = cur;
            return;
        }

        boolean bt = isBluetoothA2dp();
        if (cur > SAFE_INDEX) {
            // Normal high-volume state. Remember the level the user picked.
            if (bt) {
                setDesired(cur);
            } else if (cur != mLastSeen) {
                // Wired etc. are not our target device; keep separate target unchanged.
            }
        } else if (cur == SAFE_INDEX && mDesired > SAFE_INDEX) {
            if (mLastRestoredAt > 0 && now - mLastRestoredAt < USER_OVERRIDE_WINDOW_MS) {
                // We just restored and the user immediately pulled it down again: accept it.
                Log.i(TAG, "user lowered again after restore; accepting " + cur + " as new target");
                mLastRestoredAt = 0;
                setDesired(cur);
            } else if (bt && now - mLastRestoredAt > 300L) {
                // Silent clamp by the protection watchdog (user's target was above safe index).
                beginRestore(source + " cur=" + cur + " bt=" + bt + " screenOn=" + isScreenOn());
            } else if (!bt) {
                // On the phone speaker / wired output there is no Bluetooth watchdog count.
                setDesired(cur);
            }
        } else {
            // Below the safe index, or no remembered high target: user's explicit choice.
            if (cur != mDesired) {
                setDesired(cur);
            }
        }
        mLastSeen = cur;
    }

    private void beginRestore(String why) {
        if (mRestoring || mDesired <= SAFE_INDEX) {
            return;
        }
        mRestoring = true;
        mRestoreTarget = mDesired;
        mRestoreStart = SystemClock.elapsedRealtime();
        Log.i(TAG, "protection clamp detected (" + why + "); requesting " + mRestoreTarget);
        try {
            // AS 12: when safe volume is ACTIVE this gets parked in mPendingVolumeCommand
            // and SystemUI is asked to show the confirmation dialog.
            mAudio.setStreamVolume(AudioManager.STREAM_MUSIC, mRestoreTarget, 0);
        } catch (Throwable t) {
            Log.e(TAG, "setStreamVolume failed", t);
            mRestoring = false;
            return;
        }
        mHandler.removeCallbacks(mRestoreWatch);
        mHandler.postDelayed(mRestoreWatch, 250L);
    }

    private void finishRestore(int cur) {
        mRestoring = false;
        mLastRestoredAt = SystemClock.elapsedRealtime();
        mLastSeen = cur;
        if (mHandler != null) {
            mHandler.removeCallbacks(mRestoreWatch);
        }
        Log.i(TAG, "volume restored to " + cur + "; protection counter should be reset by SystemUI");
    }

    // ------------------------------------------------------------------------------------
    // SystemUI safe-volume dialog: AlertDialog with android:id/button1 ("yes"/"确定"/"OK").
    // ------------------------------------------------------------------------------------

    private void scanForDialog(String why) {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows == null) {
                return;
            }
            for (AccessibilityWindowInfo w : windows) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null) {
                    continue;
                }
                CharSequence pkg = root.getPackageName();
                if (pkg == null || !"com.android.systemui".contentEquals(pkg)) {
                    continue;
                }
                StringBuilder text = new StringBuilder();
                AccessibilityNodeInfo positive = findPositiveButton(root, text, 0);
                if (positive == null) {
                    continue;
                }
                String all = text.toString();
                String lower = all.toLowerCase(Locale.ROOT);
                boolean ours;
                // Match both the stock wording and Huawei's localized wording.
                if (containsAny(lower, "保护音量", "安全音量", "安全范围", "听力", "高音量", "提高音量",
                        "超出保护", "声音过大", "损伤听力", "hearing", "safe level", "safe volume",
                        "raise volume", "volume above")) {
                    ours = true;
                } else {
                    // Chinese resources may be compiled to non-UTF8/obfuscated text on some builds.
                    // In that case only accept typical AlertDialog button captions while we are
                    // actively restoring a silently clamped volume.
                    String btn = textOf(positive) + " " + descOf(positive);
                    String bl = btn.toLowerCase(Locale.ROOT);
                    ours = mRestoring && containsAny(bl.trim(), "确定", "确认", "是", "ok", "yes", "continue");
                }
                if (!ours) {
                    continue;
                }
                boolean clicked = clickNodeOrParent(positive);
                Log.i(TAG, "safe-volume dialog seen (" + why + "), click=" + clicked
                        + " button=" + textOf(positive) + " text=" + preview(all));
                if (clicked) {
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "scanForDialog error", t);
        }
    }

    private AccessibilityNodeInfo findPositiveButton(AccessibilityNodeInfo node, StringBuilder text, int depth) {
        if (node == null || depth > 40) {
            return null;
        }
        AccessibilityNodeInfo found = null;
        CharSequence t = node.getText();
        if (t != null && t.length() > 0) {
            text.append(t).append('\n');
        }
        CharSequence d = node.getContentDescription();
        if (d != null && d.length() > 0) {
            text.append(d).append('\n');
        }
        String id = node.getViewIdResourceName();
        if (id != null && (id.equals("android:id/button1") || id.endsWith(":id/button1"))) {
            found = node;
        }
        int n = node.getChildCount();
        for (int i = 0; i < n; i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) {
                continue;
            }
            AccessibilityNodeInfo r = findPositiveButton(c, text, depth + 1);
            if (r != null && found == null) {
                found = r;
            }
        }
        return found;
    }

    private boolean clickNodeOrParent(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        for (int i = 0; cur != null && i < 5; i++) {
            if (cur.isClickable() || i == 0) {
                try {
                    if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    private static String textOf(AccessibilityNodeInfo n) {
        CharSequence c = n == null ? null : n.getText();
        return c == null ? "" : c.toString();
    }

    private static String descOf(AccessibilityNodeInfo n) {
        CharSequence c = n == null ? null : n.getContentDescription();
        return c == null ? "" : c.toString();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    private static String preview(String s) {
        String one = s.replace('\n', ' ').trim();
        return one.length() > 160 ? one.substring(0, 160) + "…" : one;
    }
}
