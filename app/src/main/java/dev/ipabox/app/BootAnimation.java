// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

/**
 * Animated IpaBox logo splash drawn cleanly on PanelView while the container initializes.
 */
final class BootAnimation {
    static final float INTRO = 0.45f;
    static final float WIDTH = 200, TOP = -100, BOTTOM = 90;

    private final Bitmap logo;
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF badgeBounds = new RectF(-86f, -86f, 86f, 86f);
    private final RectF logoBounds = new RectF(-108f, -108f, 108f, 108f);

    BootAnimation(Context context) {
        logo = BitmapFactory.decodeResource(context.getResources(), R.drawable.ic_launcher_foreground);
        badgePaint.setColor(Color.WHITE);
    }

    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float in = Math.min(1f, t / 0.25f);
        float pulse = t < INTRO ? 0 : 0.5f - 0.5f * (float) Math.cos(2 * Math.PI * (t - INTRO) / 2.2f);
        float scale = (0.9f + 0.1f * in) * (1f + 0.03f * pulse);
        c.scale(scale, scale);

        int alpha = (int) (255 * in);
        badgePaint.setAlpha(alpha);
        c.drawRoundRect(badgeBounds, 40f, 40f, badgePaint);
        if (logo != null) {
            bitmapPaint.setAlpha(alpha);
            c.drawBitmap(logo, null, logoBounds, bitmapPaint);
        }
        c.restore();
    }
}
