package org.musiccloud.android;

import android.annotation.SuppressLint;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import java.util.Arrays;

@SuppressLint("ViewConstructor") // Created in code with the theme and available width.
final class RhythmBar extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] heights;
    private final float[] targets;
    private final float maximumWidth;
    private final float baseline;
    private long lastDraw;

    RhythmBar(NativeViews ui, int count, int width) {
        super(ui.context);
        heights = new float[count];
        targets = new float[count];
        maximumWidth = ui.dp(width);
        baseline = ui.dp(2);
        paint.setColor(ui.color(R.color.music_primary));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(GONE);
    }

    void setLevels(byte[] levels) {
        if (getVisibility() != VISIBLE || levels.length == 0) return;
        for (int bar = 0; bar < targets.length; bar++) {
            int start = bar * levels.length / targets.length;
            int end = Math.max(start + 1, (bar + 1) * levels.length / targets.length);
            int peak = 0;
            for (int band = start; band < end; band++) peak = Math.max(peak, levels[band] & 0xff);
            targets[bar] = peak / 255f;
        }
        invalidate();
    }

    void clear() {
        Arrays.fill(targets, 0f);
        Arrays.fill(heights, 0f);
        lastDraw = 0L;
        if (isShown()) invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        float elapsed = lastDraw == 0 ? 32f : Math.max(1f, Math.min(64f, now - lastDraw));
        lastDraw = now;
        float rise = Math.min(1f, elapsed / 48f);
        float fall = Math.min(1f, elapsed / 112f);
        float step = getWidth() / (float) heights.length;
        float width = Math.min(step * .58f, maximumWidth);
        float center = getHeight() / 2f;
        boolean changing = false;
        for (int bar = 0; bar < heights.length; bar++) {
            float distance = targets[bar] - heights[bar];
            if (Math.abs(distance) > .015f) {
                heights[bar] += distance * (distance > 0 ? rise : fall);
                changing = true;
            } else heights[bar] = targets[bar];
            float height = baseline + (getHeight() - baseline) * heights[bar];
            float left = (bar + .5f) * step - width / 2;
            paint.setAlpha(46 + Math.round(209 * heights[bar]));
            canvas.drawRoundRect(left, center - height / 2, left + width, center + height / 2, width / 2, width / 2, paint);
        }
        if (changing) postInvalidateDelayed(32);
    }
}
