package indi.somebottle.volkeep;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * A small volume meter with a tick at the system's safe-listening index.
 * No XML, no dependencies; drawn directly so the UI stays crisp at any density.
 */
public class VolumeBarView extends View {
    private static final int COLOR_TRACK = 0xFFE2E8F0;
    private static final int COLOR_SAFE_FILL = 0xFF0F766E;
    private static final int COLOR_LOUD_FILL = 0xFFD97706;
    private static final int COLOR_TICK = 0xFF475569;
    private static final int COLOR_LABEL = 0xFF64748B;

    private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mRect = new RectF();
    private final float mDensity;

    private int mProgress = 0;
    private int mMax = 15;
    private int mSafe = 10;

    public VolumeBarView(Context context) {
        super(context);
        mDensity = context.getResources().getDisplayMetrics().density;
        mTrackPaint.setColor(COLOR_TRACK);
        mFillPaint.setColor(COLOR_SAFE_FILL);
        mTickPaint.setColor(COLOR_TICK);
        mTickPaint.setStrokeWidth(dp(2f));
        mTickPaint.setStrokeCap(Paint.Cap.ROUND);
        mLabelPaint.setColor(COLOR_LABEL);
        mLabelPaint.setTextSize(sp(11f));
        mLabelPaint.setTextAlign(Paint.Align.CENTER);
        mLabelPaint.setFakeBoldText(true);
        setWillNotDraw(false);
    }

    public void setVolume(int progress, int max, int safe) {
        mProgress = Math.max(0, progress);
        mMax = Math.max(1, max);
        mSafe = Math.max(0, Math.min(safe, mMax));
        mFillPaint.setColor(mProgress > mSafe ? COLOR_LOUD_FILL : COLOR_SAFE_FILL);
        setContentDescription("当前媒体音量 " + mProgress + " 档，共 " + mMax + " 档，安全线 " + mSafe + " 档");
        invalidate();
    }

    private float dp(float value) {
        return value * mDensity;
    }

    private float sp(float value) {
        return value * getResources().getDisplayMetrics().scaledDensity;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = (int) dp(42f);
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        if (width <= 0) {
            return;
        }
        float top = dp(20f);
        float bottom = dp(32f);
        float radius = (bottom - top) / 2f;

        mRect.set(0, top, width, bottom);
        canvas.drawRoundRect(mRect, radius, radius, mTrackPaint);

        float fraction = Math.max(0f, Math.min(1f, (float) mProgress / (float) mMax));
        float fillRight = width * fraction;
        if (fillRight > 0f) {
            float minRight = Math.min(width, (bottom - top));
            mRect.set(0, top, Math.max(fillRight, minRight), bottom);
            canvas.drawRoundRect(mRect, radius, radius, mFillPaint);
        }

        float safeX = width * ((float) mSafe / (float) mMax);
        canvas.drawLine(safeX, top - dp(5f), safeX, bottom + dp(5f), mTickPaint);
        canvas.drawCircle(safeX, top - dp(5f), dp(2.4f), mTickPaint);

        String label = "安全线 " + mSafe + " 档";
        float textWidth = mLabelPaint.measureText(label);
        float textX = Math.max(textWidth / 2f, Math.min(width - textWidth / 2f, safeX));
        canvas.drawText(label, textX, dp(11f), mLabelPaint);
    }
}
