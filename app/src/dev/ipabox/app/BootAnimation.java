// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;

/**
 * Animated cube-container splash drawn cleanly on PanelView while the container initializes.
 */
final class BootAnimation {
    static final float INTRO = 2.0f;
    static final float WIDTH = 200, TOP = -100, BOTTOM = 90;
    private static final int GREEN = 0xFF3DDC84, DARK = 0xFF1A6B41, LIGHT = 0xFFF5F5F7;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path topFace = new Path(), leftFace = new Path(), rightFace = new Path(), core = new Path();

    BootAnimation() {
        topFace.moveTo(0, -64); topFace.lineTo(56, -32); topFace.lineTo(0, 0); topFace.lineTo(-56, -32); topFace.close();
        leftFace.moveTo(-56, -32); leftFace.lineTo(0, 0); leftFace.lineTo(0, 68); leftFace.lineTo(-56, 36); leftFace.close();
        rightFace.moveTo(0, 0); rightFace.lineTo(56, -32); rightFace.lineTo(56, 36); rightFace.lineTo(0, 68); rightFace.close();
        core.moveTo(0, -45); core.lineTo(22, -32); core.lineTo(0, -19); core.lineTo(-22, -32); core.close();
    }

    void draw(Canvas c, float cx, float cy, float unit, float t) {
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        float in = Math.min(1f, t / 0.5f);
        float pulse = t < INTRO ? 0 : 0.5f - 0.5f * (float) Math.cos(2 * Math.PI * (t - INTRO) / 2.2f);
        float scale = (0.9f + 0.1f * in) * (1f + 0.03f * pulse);
        c.scale(scale, scale);

        int alpha = (int) (255 * in);
        fill.setColor(DARK); fill.setAlpha(alpha); c.drawPath(leftFace, fill);
        fill.setColor(0xFF144E30); fill.setAlpha(alpha); c.drawPath(rightFace, fill);
        fill.setColor(GREEN); fill.setAlpha(alpha); c.drawPath(topFace, fill);
        fill.setColor(LIGHT); fill.setAlpha((int) (alpha * (0.75f + 0.25f * pulse))); c.drawPath(core, fill);
        c.restore();
    }
}
