package com.termux.window.control;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;

/**
 * Brief non-touchable overlay showing where an automated tap or swipe occurred.
 */
public class GestureIndicatorView extends View {

    private final float mX1;
    private final float mY1;
    private final Float mX2;
    private final Float mY2;

    private final Paint mRingPaint;
    private final Paint mFillPaint;
    private final Paint mLinePaint;

    private GestureIndicatorView(Context context, float x1, float y1, Float x2, Float y2) {
        super(context);
        mX1 = x1;
        mY1 = y1;
        mX2 = x2;
        mY2 = y2;

        mRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mRingPaint.setColor(Color.parseColor("#38BDF8"));
        mRingPaint.setStyle(Paint.Style.STROKE);
        mRingPaint.setStrokeWidth(7f);

        mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mFillPaint.setColor(Color.parseColor("#5538BDF8"));
        mFillPaint.setStyle(Paint.Style.FILL);

        mLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        mLinePaint.setColor(Color.parseColor("#22C55E"));
        mLinePaint.setStyle(Paint.Style.STROKE);
        mLinePaint.setStrokeWidth(8f);
        mLinePaint.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (mX2 != null && mY2 != null) {
            canvas.drawLine(mX1, mY1, mX2, mY2, mLinePaint);
            canvas.drawCircle(mX2, mY2, 22f, mFillPaint);
            canvas.drawCircle(mX2, mY2, 22f, mRingPaint);
        }
        canvas.drawCircle(mX1, mY1, 34f, mFillPaint);
        canvas.drawCircle(mX1, mY1, 34f, mRingPaint);
    }

    public static void show(Context context, float x1, float y1, Float x2, Float y2) {
        Handler mainHandler = new Handler(Looper.getMainLooper());
        mainHandler.post(() -> {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            int windowType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    windowType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
            );

            GestureIndicatorView view = new GestureIndicatorView(context, x1, y1, x2, y2);
            try {
                wm.addView(view, params);
                mainHandler.postDelayed(() -> {
                    try {
                        wm.removeView(view);
                    } catch (Exception ignored) {
                    }
                }, 550);
            } catch (Exception ignored) {
                // Overlay permission may not be granted; gesture still executes normally.
            }
        });
    }
}
