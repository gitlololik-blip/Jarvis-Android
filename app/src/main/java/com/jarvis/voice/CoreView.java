package com.jarvis.voice;

import android.content.Context;
import android.graphics.*;
import android.os.SystemClock;
import android.view.View;

public class CoreView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int color = Color.rgb(0, 210, 255);
    private float energy = 0.2f;
    private boolean active = true;

    public CoreView(Context c) {
        super(c);
    }

    public void state(int c, float e) {
        color = c;
        energy = e;
        invalidate();
    }

    public void animateCore(boolean value) {
        active = value;
        if (value) invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float x = getWidth() / 2f;
        float y = getHeight() / 2f;
        float r = Math.min(x, y) * 0.81f;
        if (r < 1) return;

        float t = (SystemClock.uptimeMillis() % 360000) / 1000f;
        float pulse = (float) Math.sin(t * (2 + energy * 5));
        float size = r * (0.42f + pulse * 0.035f * (1 + energy));

        paint.setStyle(Paint.Style.FILL);
        paint.setShader(new RadialGradient(
            x, y, r,
            new int[]{
                Color.argb(140, Color.red(color),
                    Color.green(color), Color.blue(color)),
                Color.argb(35, Color.red(color),
                    Color.green(color), Color.blue(color)),
                Color.TRANSPARENT
            },
            new float[]{0f, 0.55f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(x, y, r, paint);
        paint.setShader(null);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);

        for (int i = 0; i < 4; i++) {
            float radius = r * (0.58f + i * 0.12f);
            RectF rect = new RectF(
                x - radius, y - radius,
                x + radius, y + radius
            );

            paint.setColor(color);
            paint.setAlpha(120 + i * 30);
            paint.setStrokeWidth(r * (i == 1 ? 0.035f : 0.012f));

            float angle = t * (18f + i * 12f)
                * (i % 2 == 0 ? 1 : -1) * (1 + energy);

            for (int j = 0; j < 3; j++) {
                canvas.drawArc(rect, angle + j * 120f,
                    82f + i * 5f, false, paint);
            }
        }

        paint.setStrokeWidth(r * 0.009f);
        paint.setColor(color);
        paint.setAlpha(160);

        for (int i = 0; i < 72; i++) {
            double a = i * Math.PI / 36 + t * 0.13;
            float start = r * (i % 6 == 0 ? 0.96f : 1.01f);
            float end = r * 1.055f;
            canvas.drawLine(
                x + (float) Math.cos(a) * start,
                y + (float) Math.sin(a) * start,
                x + (float) Math.cos(a) * end,
                y + (float) Math.sin(a) * end,
                paint
            );
        }

        paint.setStyle(Paint.Style.FILL);
        paint.setAlpha(255);
        paint.setShader(new RadialGradient(
            x, y, size,
            new int[]{Color.WHITE, color, Color.TRANSPARENT},
            new float[]{0f, 0.35f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(x, y, size, paint);
        paint.setShader(null);

        if (active) postInvalidateDelayed(33);
    }
}
