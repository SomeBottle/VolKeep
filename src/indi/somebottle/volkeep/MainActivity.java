package indi.somebottle.volkeep;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Main screen: a live volume meter plus an interactive, auto-detecting setup guide.
 * Nothing here talks to the network.
 */
public class MainActivity extends Activity {
    private static final String TAG = "VolKeepUi";
    private static final String KEY_AUTOSTART_CONFIRMED = "autostart_confirmed";
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    // Palette
    private static final int COLOR_BG = 0xFFF3F6F8;
    private static final int COLOR_CARD = 0xFFFFFFFF;
    private static final int COLOR_CARD_STROKE = 0xFFE4EBF0;
    private static final int COLOR_TEXT = 0xFF0F172A;
    private static final int COLOR_MUTED = 0xFF64748B;
    private static final int COLOR_LINE = 0xFFE2E8F0;
    private static final int COLOR_PRIMARY = 0xFF0F766E;
    private static final int COLOR_PRIMARY_DARK = 0xFF115E59;
    private static final int COLOR_PRIMARY_SOFT = 0xFFE0F2F1;
    private static final int COLOR_HINT_BG = 0xFFEAF6F4;
    private static final int COLOR_GREEN_BG = 0xFFDCFCE7;
    private static final int COLOR_GREEN_TXT = 0xFF166534;
    private static final int COLOR_AMBER_TXT = 0xFFB45309;
    private static final int COLOR_AMBER_BG = 0xFFFEF3C7;
    private static final int COLOR_LOUD_TXT = 0xFFB45309;
    private static final int COLOR_BLUE_BG = 0xFFDBEAFE;
    private static final int COLOR_BLUE_TXT = 0xFF1D4ED8;

    private AudioManager mAudio;
    private PowerManager mPower;
    private SharedPreferences mPrefs;
    private Handler mHandler;
    private ScrollView mScroll;

    // Live card
    private TextView mBadge;
    private TextView mRoute;
    private TextView mCurrent;
    private TextView mState;
    private TextView mTarget;
    private TextView mTimer;
    private TextView mHint;
    private VolumeBarView mVolumeBar;

    // Guide
    private TextView mGuideProgress;
    private LinearLayout mGuideContainer;
    private TextView mVerifyBadge;
    private TextView mVerifyBody;

    private int mLastShownVolume = -1;
    private int mLastShownMax = -1;
    private String mLastTimerText = "";
    private final TimerEstimator mTimerEstimator = new TimerEstimator();
    private String mLastStatusSignature = "";
    private boolean mReceiverRegistered;

    private final BroadcastReceiver mVolumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && ACTION_VOLUME_CHANGED.equals(intent.getAction())) {
                refreshLive();
            }
        }
    };

    private final Runnable mTick = new Runnable() {
        @Override
        public void run() {
            refreshLive();
            String signature = currentStatusSignature();
            if (!signature.equals(mLastStatusSignature)) {
                mLastStatusSignature = signature;
                refreshGuide();
                refreshLive(); // hint and verification text depend on guide status
            }
            if (mHandler != null) {
                mHandler.postDelayed(this, 400L);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mAudio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        mPower = (PowerManager) getSystemService(Context.POWER_SERVICE);
        mPrefs = getSharedPreferences(GuardService.PREFS, MODE_PRIVATE);
        mHandler = new Handler(Looper.getMainLooper());

        getWindow().setStatusBarColor(0xFF0B3B36);
        getWindow().setNavigationBarColor(COLOR_BG);
        if (Build.VERSION.SDK_INT >= 26) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        mScroll = new ScrollView(this);
        mScroll.setFillViewport(true);
        mScroll.setBackgroundColor(COLOR_BG);
        mScroll.setClipToPadding(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(14), dp(20), dp(34));
        mScroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(mScroll);

        root.addView(buildHeader());
        root.addView(buildVolumeCard(), marginTop(18));

        // Generous breathing room between the live card and the guide section.
        root.addView(buildGuideHeading(), marginTop(42));
        mGuideContainer = new LinearLayout(this);
        mGuideContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(mGuideContainer, matchWrap());

        // Keep the verification card clearly separated from the last step card above it.
        root.addView(buildVerifyCard(), marginTop(26));
        root.addView(buildFooter(), marginTop(22));

        mLastStatusSignature = currentStatusSignature();
        refreshGuide();
        refreshLive();

        // Test hook for automated UI screenshots: adb ... --ei scroll_y <dp>. Harmless in normal use.
        schedulePreviewScroll(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        schedulePreviewScroll(intent);
    }

    private void schedulePreviewScroll(Intent intent) {
        final int previewScrollDp = intent == null ? 0 : intent.getIntExtra("scroll_y", 0);
        if (previewScrollDp <= 0 || mScroll == null || mHandler == null) {
            return;
        }
        mHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                mScroll.scrollTo(0, dp(previewScrollDp));
            }
        }, 450L);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!mReceiverRegistered) {
            IntentFilter filter = new IntentFilter(ACTION_VOLUME_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(mVolumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(mVolumeReceiver, filter);
            }
            mReceiverRegistered = true;
        }
        // UI was paused: don't count that gap as active playback time in the estimate.
        mTimerEstimator.onResume(SystemClock.elapsedRealtime());
        mHandler.removeCallbacks(mTick);
        mHandler.post(mTick);
        // Coming back from a system settings page: re-detect completed steps immediately.
        String signature = currentStatusSignature();
        if (!signature.equals(mLastStatusSignature)) {
            mLastStatusSignature = signature;
            refreshGuide();
        }
    }

    @Override
    protected void onPause() {
        if (mHandler != null) {
            mHandler.removeCallbacks(mTick);
        }
        if (mReceiverRegistered) {
            try {
                unregisterReceiver(mVolumeReceiver);
            } catch (Throwable ignored) {
            }
            mReceiverRegistered = false;
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (mHandler != null) {
            mHandler.removeCallbacksAndMessages(null);
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------------------------
    // Header
    // ------------------------------------------------------------------------------------

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gradient = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF0F766E, 0xFF115E59, 0xFF134E4A});
        gradient.setCornerRadius(dp(26));
        header.setBackground(gradient);
        header.setPadding(dp(22), dp(20), dp(22), dp(20));
        header.setElevation(dp(3));

        TextView eyebrow = text("夜间蓝牙听歌 · 本机运行", 12, 0xCCFFFFFF, true);
        eyebrow.setLetterSpacing(0.06f);
        header.addView(eyebrow);

        TextView title = text("蓝牙音量守护", 26, Color.WHITE, true);
        LinearLayout.LayoutParams titleLp = wrapWrap();
        titleLp.topMargin = dp(6);
        title.setLetterSpacing(0.01f);
        header.addView(title, titleLp);

        TextView subtitle = text("自动恢复被系统安全保护压低的蓝牙音量", 13, 0xD9FFFFFF, false);
        LinearLayout.LayoutParams subLp = wrapWrap();
        subLp.topMargin = dp(6);
        header.addView(subtitle, subLp);

        mBadge = text("正在检查…", 13, COLOR_GREEN_TXT, true);
        mBadge.setGravity(Gravity.CENTER);
        mBadge.setPadding(dp(14), dp(7), dp(14), dp(7));
        mBadge.setBackground(rounded(0xFFFFFFFF, 100));
        LinearLayout.LayoutParams badgeLp = wrapWrap();
        badgeLp.topMargin = dp(16);
        header.addView(mBadge, badgeLp);
        return header;
    }

    // ------------------------------------------------------------------------------------
    // Live volume card
    // ------------------------------------------------------------------------------------

    private View buildVolumeCard() {
        LinearLayout card = card();

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("实时媒体音量", 16, COLOR_TEXT, true);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mRoute = text("检测中…", 12, COLOR_PRIMARY, true);
        mRoute.setGravity(Gravity.CENTER);
        mRoute.setPadding(dp(11), dp(5), dp(11), dp(5));
        mRoute.setBackground(rounded(COLOR_PRIMARY_SOFT, 100));
        head.addView(mRoute, wrapWrap());
        card.addView(head);

        LinearLayout numberRow = new LinearLayout(this);
        numberRow.setOrientation(LinearLayout.HORIZONTAL);
        numberRow.setGravity(Gravity.BOTTOM);
        mCurrent = text("0", 58, COLOR_PRIMARY, true);
        // Keep font padding so the tall display digits are never clipped at the top.
        mCurrent.setIncludeFontPadding(true);
        mCurrent.setPadding(0, dp(1), 0, 0);
        numberRow.addView(mCurrent, wrapWrap());
        TextView unit = text(" / 15 档", 18, COLOR_MUTED, false);
        unit.setPadding(0, 0, 0, dp(9));
        numberRow.addView(unit, wrapWrap());
        View spacer = new View(this);
        numberRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        mState = text("", 13, COLOR_MUTED, true);
        mState.setGravity(Gravity.END);
        mState.setLineSpacing(dp(2), 1f);
        mState.setPadding(0, 0, 0, dp(8));
        numberRow.addView(mState, wrapWrap());
        LinearLayout.LayoutParams numberLp = matchWrap();
        numberLp.topMargin = dp(12);
        card.addView(numberRow, numberLp);

        mVolumeBar = new VolumeBarView(this);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        barLp.topMargin = dp(6);
        card.addView(mVolumeBar, barLp);

        View divider = new View(this);
        divider.setBackgroundColor(COLOR_LINE);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        divLp.topMargin = dp(8);
        card.addView(divider, divLp);

        mTarget = text("尚未记录", 15, COLOR_MUTED, true);
        card.addView(infoRow("已记住的目标音量", mTarget), marginTop(14));
        mTimer = text("读取中…", 13, COLOR_MUTED, true);
        card.addView(infoRow("保护计时累计", mTimer), marginTop(10));

        mHint = text("", 13, COLOR_PRIMARY_DARK, false);
        mHint.setLineSpacing(dp(2), 1f);
        mHint.setPadding(dp(13), dp(11), dp(13), dp(11));
        mHint.setBackground(rounded(COLOR_HINT_BG, 12));
        card.addView(mHint, marginTop(15));
        return card;
    }

    private View infoRow(String label, TextView value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = text(label, 14, COLOR_MUTED, false);
        row.addView(l, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        value.setGravity(Gravity.END);
        row.addView(value, wrapWrap());
        return row;
    }

    private void refreshLive() {
        if (mAudio == null || mCurrent == null) {
            return;
        }
        int cur = -1;
        int max = 15;
        try {
            cur = mAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
            max = mAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        } catch (Throwable t) {
            Log.w(TAG, "read volume failed", t);
        }
        if (cur < 0) {
            return;
        }
        final int safe = GuardService.SAFE_INDEX;
        final boolean bt = isBluetoothA2dp();
        final int desired = mPrefs.getInt(GuardService.KEY_DESIRED, -1);
        int timer = -1;
        try {
            timer = Settings.Secure.getInt(getContentResolver(),
                    "unsafe_volume_music_active_ms_bt", -1);
        } catch (Throwable ignored) {
        }

        if (cur != mLastShownVolume || max != mLastShownMax) {
            mLastShownVolume = cur;
            mLastShownMax = max;
            mCurrent.setText(String.valueOf(cur));
            boolean loud = cur > safe;
            mCurrent.setTextColor(loud ? COLOR_LOUD_TXT : COLOR_PRIMARY);
            mVolumeBar.setVolume(cur, max, safe);
            if (loud) {
                mState.setText("高于安全线\n计入保护时长");
                mState.setTextColor(COLOR_AMBER_TXT);
            } else {
                mState.setText("处于安全区\n不计入保护时长");
                mState.setTextColor(COLOR_PRIMARY);
            }
        }

        if (bt) {
            mRoute.setText("蓝牙 A2DP");
            mRoute.setTextColor(COLOR_PRIMARY);
            mRoute.setBackground(rounded(COLOR_PRIMARY_SOFT, 100));
        } else {
            mRoute.setText("非蓝牙输出");
            mRoute.setTextColor(COLOR_MUTED);
            mRoute.setBackground(rounded(0xFFEEF2F6, 100));
        }

        if (desired >= 0) {
            mTarget.setText(desired + " 档");
            mTarget.setTextColor(desired > safe ? COLOR_PRIMARY : COLOR_MUTED);
        } else {
            mTarget.setText("尚未记录");
            mTarget.setTextColor(COLOR_MUTED);
        }

        boolean accumulating = false;
        if (bt && cur > safe) {
            try {
                accumulating = mAudio.isMusicActive();
            } catch (Throwable ignored) {
            }
        }
        long shownTimer = mTimerEstimator.onSample(timer, SystemClock.elapsedRealtime(), accumulating);
        if (shownTimer >= 0) {
            String timerText = "约 " + TimerEstimator.formatDuration(shownTimer) + " / 19 小时";
            if (!timerText.equals(mLastTimerText)) {
                mLastTimerText = timerText;
                mTimer.setText(timerText);
            }
        } else {
            mLastTimerText = "";
            mTimer.setText("未知");
        }

        boolean accessibility = isAccessibilityEnabled();
        String hint;
        int hintColor;
        int hintBg;
        if (!accessibility) {
            hint = "还没开启无障碍服务：请先完成下方第 1 步，触发保护时才能自动点“确定”。";
            hintColor = COLOR_AMBER_TXT;
            hintBg = COLOR_AMBER_BG;
        } else if (bt && desired > safe) {
            hint = "目标 " + desired + " 档已记住：被系统压回 10 档时，"
                    + "会自动请求恢复并替你确认，无需手动操作。";
            hintColor = COLOR_PRIMARY_DARK;
            hintBg = COLOR_HINT_BG;
        } else if (bt) {
            hint = "蓝牙已连接。现在把媒体音量调到 11～15 档，小工具会把该档位记为恢复目标。";
            hintColor = COLOR_PRIMARY_DARK;
            hintBg = COLOR_HINT_BG;
        } else {
            hint = "连接蓝牙耳机并播放后，把媒体音量调到 11～15 档；这里会实时跟随你的按键变化并记住目标。";
            hintColor = COLOR_PRIMARY_DARK;
            hintBg = COLOR_HINT_BG;
        }
        mHint.setText(hint);
        mHint.setTextColor(hintColor);
        mHint.setBackground(rounded(hintBg, 12));

        refreshVerify(bt, desired, accessibility, safe);
    }

    // ------------------------------------------------------------------------------------
    // Interactive setup guide
    // ------------------------------------------------------------------------------------

    private View buildGuideHeading() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("配置引导", 19, COLOR_TEXT, true);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mGuideProgress = text("", 13, COLOR_PRIMARY, true);
        top.addView(mGuideProgress, wrapWrap());
        box.addView(top);
        TextView sub = text("按顺序完成下面的步骤；系统状态会自动检测，完成后会变绿。", 13, COLOR_MUTED, false);
        sub.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams subLp = matchWrap();
        subLp.topMargin = dp(6);
        subLp.bottomMargin = dp(12);
        box.addView(sub, subLp);
        return box;
    }

    private void refreshGuide() {
        if (mGuideContainer == null || mGuideProgress == null) {
            return;
        }
        final boolean accessibility = isAccessibilityEnabled();
        final boolean battery = isIgnoringBatteryOptimizations();
        final boolean autostart = mPrefs.getBoolean(KEY_AUTOSTART_CONFIRMED, false);
        int done = (accessibility ? 1 : 0) + (battery ? 1 : 0) + (autostart ? 1 : 0);
        mGuideProgress.setText("已完成 " + done + " / 3 步");
        updateHeaderBadge(accessibility, battery, autostart);
        mGuideContainer.removeAllViews();

        // Step 1: accessibility service (required, detected automatically)
        View actions1 = null;
        if (!accessibility) {
            actions1 = actionRow(
                    button("去开启无障碍", true, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            openAccessibilitySettings();
                        }
                    }));
        }
        String desc1 = "核心步骤。用于点击系统弹出的安全音量确认框；同时也是系统在开机后自动拉起本服务的入口。\n"
                + "路径：设置 → 辅助功能 → 无障碍 → 已下载的应用 / 已安装的服务 → 蓝牙音量守护 → 开启。";
        mGuideContainer.addView(buildStepCard(1, true, accessibility, "开启无障碍服务", desc1, actions1));

        // Step 2: battery optimization whitelist (detected automatically)
        View actions2 = null;
        if (!battery) {
            actions2 = actionRow(
                    button("允许后台运行", true, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            openBatterySettings();
                        }
                    }));
        }
        String desc2 = "防止夜间息屏、系统进入 Doze 待机后限制后台运行。\n"
                + "系统会弹出“忽略电池优化”的确认框，请选择“允许”。";
        mGuideContainer.addView(buildStepCard(2, true, battery, "忽略电池优化", desc2, actions2), marginTop(12));

        // Step 3: Huawei App launch management (manual confirmation on HarmonyOS)
        View actions3 = null;
        if (!autostart) {
            actions3 = actionRow(
                    button("打开应用信息", true, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            openAppLaunchManager();
                        }
                    }),
                    button("我已完成设置", false, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mPrefs.edit().putBoolean(KEY_AUTOSTART_CONFIRMED, true).apply();
                            Toast.makeText(MainActivity.this, "已记录，本步骤显示为已完成", Toast.LENGTH_SHORT).show();
                            mLastStatusSignature = currentStatusSignature();
                            refreshGuide();
                            refreshLive();
                        }
                    }));
        } else {
            actions3 = actionRow(
                    button("重新设置", false, new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            mPrefs.edit().putBoolean(KEY_AUTOSTART_CONFIRMED, false).apply();
                            mLastStatusSignature = currentStatusSignature();
                            refreshGuide();
                            refreshLive();
                            openAppLaunchManager();
                        }
                    }));
        }
        String desc3 = "华为省电策略可能清理第三方后台，建议手动允许自启动（系统不开放读取，需你完成后点“我已完成设置”）。\n"
                + "路径：设置 → 电池 → 应用启动管理（或 手机管家 → 应用启动管理）→ 蓝牙音量守护 → 关闭“自动管理” → 打开“允许自启动 / 允许关联启动 / 允许后台活动”。\n"
                + "本工具是无障碍服务，通常开机后会被系统自动拉起；完成这一步会更稳。";
        mGuideContainer.addView(buildStepCard(3, false, autostart, "允许后台自启动", desc3, actions3), marginTop(12));
    }

    private View buildStepCard(int index, boolean required, boolean done, String titleText,
                               String descText, View actions) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.TOP);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        card.setBackground(roundedStroke(COLOR_CARD, 20, COLOR_CARD_STROKE));
        card.setElevation(dp(1));

        TextView number = text(done ? "✓" : String.valueOf(index), 15,
                done ? COLOR_GREEN_TXT : Color.WHITE, true);
        number.setGravity(Gravity.CENTER);
        number.setIncludeFontPadding(false);
        number.setBackground(rounded(done ? COLOR_GREEN_BG : COLOR_PRIMARY, 100));
        card.addView(number, new LinearLayout.LayoutParams(dp(32), dp(32)));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        bodyLp.leftMargin = dp(13);
        card.addView(body, bodyLp);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(titleText, 15, COLOR_TEXT, true);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String status = done ? "已完成" : (required ? "待完成" : "推荐设置");
        int statusColor = done ? COLOR_GREEN_TXT : (required ? COLOR_AMBER_TXT : COLOR_PRIMARY);
        int statusBg = done ? COLOR_GREEN_BG : (required ? COLOR_AMBER_BG : COLOR_PRIMARY_SOFT);
        TextView pill = text(status, 12, statusColor, true);
        pill.setPadding(dp(9), dp(3), dp(9), dp(3));
        pill.setBackground(rounded(statusBg, 100));
        titleRow.addView(pill, wrapWrap());
        body.addView(titleRow);

        TextView desc = text(descText, 13, COLOR_MUTED, false);
        desc.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams descLp = matchWrap();
        descLp.topMargin = dp(7);
        body.addView(desc, descLp);

        if (actions != null) {
            LinearLayout.LayoutParams actionLp = wrapWrap();
            actionLp.topMargin = dp(12);
            body.addView(actions, actionLp);
        }
        return card;
    }

    private LinearLayout actionRow(View... buttons) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = wrapWrap();
            if (i > 0) {
                lp.leftMargin = dp(8);
            }
            row.addView(buttons[i], lp);
        }
        return row;
    }

    private TextView button(String label, boolean primary, View.OnClickListener listener) {
        TextView b = text(label, 13, primary ? Color.WHITE : COLOR_PRIMARY_DARK, true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
        b.setBackground(rounded(primary ? COLOR_PRIMARY : COLOR_PRIMARY_SOFT, 100));
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(listener);
        b.setElevation(primary ? dp(1) : 0);
        return b;
    }

    private void updateHeaderBadge(boolean accessibility, boolean battery, boolean autostart) {
        if (mBadge == null) {
            return;
        }
        if (!accessibility) {
            mBadge.setText("● 守护未开启");
            mBadge.setTextColor(0xFF991B1B);
            mBadge.setBackground(rounded(0xFFFEE2E2, 100));
        } else if (!battery) {
            mBadge.setText("● 守护中 · 建议允许后台运行");
            mBadge.setTextColor(0xFF92400E);
            mBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
        } else if (!autostart) {
            mBadge.setText("● 守护中 · 建议设置自启动");
            mBadge.setTextColor(COLOR_PRIMARY_DARK);
            mBadge.setBackground(rounded(0xFFFFFFFF, 100));
        } else {
            mBadge.setText("● 守护已就绪");
            mBadge.setTextColor(COLOR_GREEN_TXT);
            mBadge.setBackground(rounded(0xFFECFDF5, 100));
        }
    }

    // ------------------------------------------------------------------------------------
    // Verification card (reflects live route / remembered target)
    // ------------------------------------------------------------------------------------

    private View buildVerifyCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(15), dp(16), dp(15));
        card.setBackground(roundedStroke(0xFFE8F6F3, 20, 0xFFB9E3DC));
        card.setElevation(0);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("效果验证", 15, COLOR_PRIMARY_DARK, true);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mVerifyBadge = text("待验证", 12, COLOR_AMBER_TXT, true);
        mVerifyBadge.setPadding(dp(9), dp(3), dp(9), dp(3));
        mVerifyBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
        top.addView(mVerifyBadge, wrapWrap());
        card.addView(top);

        mVerifyBody = text("", 13, 0xFF134E4A, false);
        mVerifyBody.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams bodyLp = matchWrap();
        bodyLp.topMargin = dp(8);
        card.addView(mVerifyBody, bodyLp);

        TextView openBt = text("打开系统蓝牙设置 ›", 13, COLOR_PRIMARY, true);
        openBt.setPadding(0, dp(10), 0, dp(4));
        openBt.setClickable(true);
        openBt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "无法打开蓝牙设置，请手动进入系统设置", Toast.LENGTH_SHORT).show();
                }
            }
        });
        card.addView(openBt, wrapWrap());
        return card;
    }

    private void refreshVerify(boolean bt, int desired, boolean accessibility, int safe) {
        if (mVerifyBody == null || mVerifyBadge == null) {
            return;
        }
        boolean battery = isIgnoringBatteryOptimizations();
        boolean autostart = mPrefs.getBoolean(KEY_AUTOSTART_CONFIRMED, false);
        if (!accessibility) {
            mVerifyBadge.setText("等待第1步");
            mVerifyBadge.setTextColor(COLOR_AMBER_TXT);
            mVerifyBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
            mVerifyBody.setText("先开启无障碍服务。完成后回到这里，步骤 1 会自动变成“已完成”。");
        } else if (!bt) {
            mVerifyBadge.setText("等待连接耳机");
            mVerifyBadge.setTextColor(COLOR_AMBER_TXT);
            mVerifyBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
            mVerifyBody.setText("连接蓝牙耳机并播放音乐，按音量键把媒体音量调到 11～15 档。上方“实时媒体音量”会立即变化，“已记住的目标音量”会自动更新。");
        } else if (desired <= safe) {
            mVerifyBadge.setText("等待设定音量");
            mVerifyBadge.setTextColor(COLOR_AMBER_TXT);
            mVerifyBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
            mVerifyBody.setText("蓝牙耳机已连接。现在按音量 + 把媒体音量调到 11～15 档，本工具才会把它记为自动恢复的目标。");
        } else if (!battery) {
            mVerifyBadge.setText("建议完成第2步");
            mVerifyBadge.setTextColor(COLOR_AMBER_TXT);
            mVerifyBadge.setBackground(rounded(COLOR_AMBER_BG, 100));
            mVerifyBody.setText("已记住目标 " + desired + " 档。建议先完成第 2 步允许后台运行，再锁屏播放验证：触发保护时会自动恢复到 " + desired + " 档。");
        } else {
            mVerifyBadge.setText("可以测试");
            mVerifyBadge.setTextColor(COLOR_GREEN_TXT);
            mVerifyBadge.setBackground(rounded(COLOR_GREEN_BG, 100));
            String tail = autostart ? "" : "\n第 3 步是华为省电策略下的推荐项，可稍后按需完成。";
            mVerifyBody.setText("已记住目标 " + desired + " 档。可以锁屏播放测试：音量被压回 10 档时会自动恢复到 "
                    + desired + " 档，保护计时也会归零重新累计。" + tail);
        }
    }

    private View buildFooter() {
        TextView footer = text("本工具不联网、不收集数据，只读取媒体音量并识别系统自带的安全音量确认框。\n"
                + "触发原理：蓝牙音乐音量高于安全线（10 档）时，系统按播放时间累计，约 19 小时后强制压回 10 档；本工具在此时自动请求恢复并点击“确定”，由系统将计时清零。\n"
                + "保护计时由系统约每分钟写入一次；本页在蓝牙高音量播放时按秒实时估算，暂停或离开页面后以系统值为准。\n"
                + "想手动停在 10 档：被恢复后 20 秒内再次调低，即会接受为新的目标音量。",
                12, COLOR_MUTED, false);
        footer.setLineSpacing(dp(3), 1f);
        return footer;
    }

    // ------------------------------------------------------------------------------------
    // Status detection and actions
    // ------------------------------------------------------------------------------------

    private String currentStatusSignature() {
        return (isAccessibilityEnabled() ? "1" : "0")
                + (isIgnoringBatteryOptimizations() ? "1" : "0")
                + (mPrefs.getBoolean(KEY_AUTOSTART_CONFIRMED, false) ? "1" : "0");
    }

    private boolean isAccessibilityEnabled() {
        try {
            int enabled = Settings.Secure.getInt(getContentResolver(), "accessibility_enabled", 0);
            if (enabled != 1) {
                return false;
            }
            String list = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(list)) {
                return false;
            }
            String expectedPkg = getPackageName();
            String expectedClass = GuardService.class.getName();
            for (String item : list.split(":")) {
                ComponentName cn = ComponentName.unflattenFromString(item);
                if (cn == null) {
                    continue;
                }
                String cls = cn.getClassName();
                if (expectedPkg.equals(cn.getPackageName())
                        && (expectedClass.equals(cls) || (cls != null && cls.endsWith(".GuardService")))) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "read accessibility state failed", t);
        }
        return false;
    }

    private boolean isIgnoringBatteryOptimizations() {
        try {
            return mPower != null && mPower.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isBluetoothA2dp() {
        try {
            if (mAudio != null && mAudio.isBluetoothA2dpOn()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (mAudio != null) {
                for (AudioDeviceInfo d : mAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void openAccessibilitySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Toast.makeText(this, "请找到“蓝牙音量守护”并开启", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开无障碍设置，请手动进入：设置 → 辅助功能 → 无障碍", Toast.LENGTH_LONG).show();
        }
    }

    private void openBatterySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return;
        } catch (Throwable t) {
            Log.w(TAG, "request ignore battery optimizations failed", t);
        }
        try {
            Intent intent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Toast.makeText(this, "请在列表中找到“蓝牙音量守护”，选择“不限制/允许后台运行”", Toast.LENGTH_LONG).show();
        } catch (Throwable t2) {
            Toast.makeText(this, "无法打开电池优化设置，请手动进入：设置 → 电池 → 更多电池设置 → 休眠时始终保持网络连接/忽略电池优化", Toast.LENGTH_LONG).show();
        }
    }

    private void openAppLaunchManager() {
        // HarmonyOS / EMUI App launch management. The vendor activity is exported but guarded
        // by a Huawei signature permission on some builds; fall back to App info if refused.
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName("com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Log.i(TAG, "opened Huawei startup manager");
            return;
        } catch (Throwable t) {
            Log.w(TAG, "direct Huawei startup manager unavailable: " + t);
        }
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            Toast.makeText(this,
                    "华为未开放直达入口：请在应用信息或“设置 → 电池 → 应用启动管理”中按页面路径设置。",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this,
                    "请手动进入：设置 → 电池 → 应用启动管理（或手机管家 → 应用启动管理）→ 蓝牙音量守护",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------------------------
    // Small UI helpers
    // ------------------------------------------------------------------------------------

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(roundedStroke(COLOR_CARD, 22, COLOR_CARD_STROKE));
        card.setElevation(dp(2));
        return card;
    }

    private TextView text(String value, float sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        tv.setTextColor(color);
        tv.setTypeface(bold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setIncludeFontPadding(true);
        return tv;
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private GradientDrawable roundedStroke(int color, float radiusDp, int strokeColor) {
        GradientDrawable d = rounded(color, radiusDp);
        d.setStroke(Math.max(1, dp(1)), strokeColor);
        return d;
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }

    private LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams marginTop(int topPx) {
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = topPx;
        return lp;
    }

}
