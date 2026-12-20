package com.dsh.pngviewer;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Material 3 Expressive style wavy linear progress indicator.
 * Draws a sine-wave track; the filled part uses the theme primary colour and
 * the wave slowly travels while progress is in flight.
 */
public class WavyProgressBar extends View {
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path trackPath = new Path();
    private final Path activePath = new Path();

    private final float stroke;
    private final float amplitude;
    private final float wavelength;

    private int progress = 0;
    private float phase = 0f;
    private ValueAnimator animator;

    public WavyProgressBar(Context context) {
        this(context, null);
    }

    public WavyProgressBar(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        stroke = 3f * density;
        amplitude = 4f * density;
        wavelength = 36f * density;

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(stroke);
        trackPaint.setStrokeCap(Paint.Cap.ROUND);
        trackPaint.setStrokeJoin(Paint.Join.ROUND);
        activePaint.setStyle(Paint.Style.STROKE);
        activePaint.setStrokeWidth(stroke);
        activePaint.setStrokeCap(Paint.Cap.ROUND);
        activePaint.setStrokeJoin(Paint.Join.ROUND);

        android.content.res.Resources.Theme theme = getContext().getTheme();
        activePaint.setColor(getResources().getColor(R.color.accent, theme));
        trackPaint.setColor(getResources().getColor(R.color.outline_variant, theme));
    }

    public void setProgress(int value) {
        if (value < 0) {
            value = 0;
        }
        if (value > 100) {
            value = 100;
        }
        if (value == progress) {
            return;
        }
        progress = value;
        if (value > 0 && value < 100) {
            startAnim();
        } else {
            stopAnim();
        }
        invalidate();
    }

    public int getProgress() {
        return progress;
    }

    private void startAnim() {
        if (animator != null && animator.isRunning()) {
            return;
        }
        if (!isAttachedToWindow() || getVisibility() != VISIBLE) {
            return;
        }
        animator = ValueAnimator.ofFloat(0f, (float) (Math.PI * 2));
        animator.setDuration(1500);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setRepeatMode(ValueAnimator.RESTART);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                phase = (float) animation.getAnimatedValue();
                invalidate();
            }
        });
        animator.start();
    }

    private void stopAnim() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (progress > 0 && progress < 100) {
            startAnim();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnim();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE) {
            if (progress > 0 && progress < 100) {
                startAnim();
            }
        } else {
            stopAnim();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        invalidate();
    }

    private void buildPath(Path path, float offsetPhase) {
        float w = getWidth();
        float cy = getHeight() / 2f;
        float inset = stroke / 2f;
        float k = (float) (Math.PI * 2 / wavelength);
        path.reset();
        boolean first = true;
        for (float x = inset; x <= w - inset + 0.01f; x += 2f) {
            float y = cy + amplitude * (float) Math.sin(k * x - offsetPhase);
            if (first) {
                path.moveTo(x, y);
                first = false;
            } else {
                path.lineTo(x, y);
            }
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        if (w <= 0) {
            return;
        }
        buildPath(trackPath, phase);
        canvas.drawPath(trackPath, trackPaint);
        if (progress > 0) {
            float fraction = progress / 100f;
            buildPath(activePath, phase);
            canvas.save();
            canvas.clipRect(0f, 0f, w * fraction, getHeight());
            canvas.drawPath(activePath, activePaint);
            canvas.restore();
        }
    }
}
