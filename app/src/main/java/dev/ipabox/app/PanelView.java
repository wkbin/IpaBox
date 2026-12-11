// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.Window;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Container display surface hosting the zero-copy DisplayLink layer and touch/back bridging.
 */
final class PanelView extends SurfaceView implements SurfaceHolder.Callback, PanelLink.Listener {
    private volatile int requestedHz;
    private int activeDisplayModeId;
    private long lastModeCheckFrames;
    private volatile boolean modeIdle;
    private final Runnable idleDisplayMode = this::checkIdleDisplayMode;
    private static final long IDLE_VRR_MS = 1000;
    private static final float TOP_EDGE_GUARD_FRACTION = 0.048f;
    private static final float BOTTOM_EDGE_GUARD_FRACTION = 0.028f;
    private static final float DEFAULT_ASPECT = 1170f / 2532f;
    private static final float MAX_FILL_STRETCH_RATIO = 1.20f;
    private static final int MAX_FINGERS = 5;
    private static final float GESTURE_EXCLUSION_HEIGHT_DP = 200f;
    private static final float GESTURE_EXCLUSION_WIDTH_DP = 48f;
    private static final long SPLASH_AFTER_MS = 300, SPLASH_FADE_MS = 180;
    private static final float SPLASH_WIDTH = 0.22f;
    private static final long READY_AT_LATEST_MS = 120_000;
    private static final long QUIET_MS = 100, MOVING_MS = 600, NO_FRAMES_MS = 3000;

    private final Object lock = new Object();
    private Bitmap frame;
    private boolean surfaceReady;
    private volatile boolean panelOn = true;
    private boolean connected;
    private boolean ready;
    private long connectedAt;
    private long readyAt, framesAtReady, framesSeen, lastFrameAt, firstFrameAt;
    private long linkFrames;
    private volatile long laidOutSize;
    private final RectF screen = new RectF();
    private int exclusionWidth, exclusionHeight;
    private float exclusionDensity;
    private boolean exclusionActive;
    private final AtomicBoolean exclusionRefreshQueued = new AtomicBoolean();
    private final Runnable exclusionRefresh = () -> {
        exclusionRefreshQueued.set(false);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(getWidth(), getHeight());
    };
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] pointerOfFinger = new int[MAX_FINGERS];
    private boolean waking;
    private volatile String status = "", statusDetail = "";
    private PanelLink link;

    private final BootAnimation animation;
    private long downSince = SystemClock.uptimeMillis();
    private long splashStart;
    private long splashFade;
    private boolean ticking;
    private final Choreographer.FrameCallback tick = nanos -> {
        ticking = false;
        draw();
        keepMoving();
    };

    PanelView(Context context) {
        super(context);
        animation = new BootAnimation(context);
        getHolder().addCallback(this);
        textPaint.setColor(Color.LTGRAY);
        textPaint.setTextAlign(Paint.Align.CENTER);
        java.util.Arrays.fill(pointerOfFinger, -1);
    }

    void setStatus(String line, String detail) {
        status = line;
        statusDetail = detail;
        draw();
    }

    void setLink(PanelLink link) {
        synchronized (lock) { this.link = link; }
        onConnection(link, false);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(right - left, bottom - top);
    }

    private void refreshGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateGestureExclusion(getWidth(), getHeight());
        } else if (exclusionRefreshQueued.compareAndSet(false, true)) {
            post(exclusionRefresh);
        }
    }

    @android.annotation.TargetApi(29)
    private void updateGestureExclusion(int width, int height) {
        if (!showsIos()) {
            if (exclusionActive || exclusionWidth != 0) {
                exclusionActive = false;
                exclusionWidth = exclusionHeight = 0;
                setSystemGestureExclusionRects(Collections.emptyList());
            }
            return;
        }
        if (width <= 0 || height <= 0) return;
        float density = getResources().getDisplayMetrics().density;
        if (exclusionActive && width == exclusionWidth && height == exclusionHeight
                && density == exclusionDensity) return;
        int exclW = Math.min(width / 2, (int) Math.ceil(GESTURE_EXCLUSION_WIDTH_DP * density));
        int exclH = Math.min(height, (int) (GESTURE_EXCLUSION_HEIGHT_DP * density));
        if (exclW <= 0 || exclH <= 0) return;
        exclusionActive = true;
        exclusionWidth = width;
        exclusionHeight = height;
        exclusionDensity = density;
        int exclTop = (height - exclH) / 2;
        setSystemGestureExclusionRects(Arrays.asList(
                new Rect(0, exclTop, exclW, exclTop + exclH),
                new Rect(width - exclW, exclTop, width, exclTop + exclH)));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        int hz = requestedHz;
        if (hz > 0) onRefreshRate(hz);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (lock) {
            surfaceReady = true;
            downSince = SystemClock.uptimeMillis();
        }
        DisplayLink.surface(this, holder.getSurface());
        placeLayer();
        int hz = requestedHz;
        if (hz > 0) onRefreshRate(hz);
        draw();
        keepMoving();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        layoutScreen(width, height);
        draw();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        DisplayLink.surface(this, null);
        synchronized (lock) {
            surfaceReady = false;
        }
    }

    void refreshLayout() {
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            layoutScreen(w, h);
            draw();
        }
    }

    private void layoutScreen(int width, int height) {
        if (width <= 0 || height <= 0) return;
        float aspect = DEFAULT_ASPECT;
        boolean hasFrame;
        long hostSize = 0;
        synchronized (lock) {
            hasFrame = frame != null && frame.getHeight() > 0;
            if (hasFrame) aspect = (float) frame.getWidth() / frame.getHeight();
        }
        if (!hasFrame) {
            hostSize = DisplayLink.frameSize();
            int fw = (int) (hostSize >>> 32), fh = (int) hostSize;
            if (fw > 0 && fh > 0) {
                aspect = (float) fw / fh;
            } else {
                hostSize = 0;
            }
        }
        laidOutSize = hostSize;
        float hostAspect = (float) width / height;
        float ratio = Math.max(hostAspect / aspect, aspect / hostAspect);
        if (ContainerSettings.isFillScreenEnabled(getContext()) && ratio <= MAX_FILL_STRETCH_RATIO) {
            synchronized (lock) {
                screen.set(0f, 0f, width, height);
            }
            placeLayer();
            return;
        }
        float w = Math.min(width, height * aspect), h = w / aspect;
        float left = (width - w) / 2, top = (height - h) / 2;
        synchronized (lock) {
            screen.set(left, top, left + w, top + h);
        }
        placeLayer();
    }

    private void placeLayer() {
        int l, t, w, h;
        float alpha;
        synchronized (lock) {
            l = Math.round(screen.left);
            t = Math.round(screen.top);
            w = Math.round(screen.width());
            h = Math.round(screen.height());
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        DisplayLink.panel(this, l, t, w, h, panelOn);
    }

    private void draw() {
        float alpha;
        boolean byFrame;
        synchronized (lock) {
            if (!surfaceReady) return;
            byFrame = frame == null;
        }
        if (byFrame) layoutByFrameSize();
        synchronized (lock) {
            if (!surfaceReady) return;
            Canvas c = getHolder().lockHardwareCanvas();
            if (c == null) return;
            try {
                c.drawColor(Color.BLACK);
                c.save();
                c.clipRect(screen);
                long now = SystemClock.uptimeMillis();
                float shown = iosShown(now);
                if (frame != null && panelOn && shown > 0) c.drawBitmap(frame, null, screen, bitmapPaint);
                if (splashStart != 0) drawSplash(c, splashTime(now), frame != null ? 1 - shown : 1);
                c.restore();
            } finally {
                getHolder().unlockCanvasAndPost(c);
            }
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        refreshGestureExclusion();
    }

    void layoutByFrameSize() {
        long size = DisplayLink.frameSize();
        if (size == 0 || size == laidOutSize) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        layoutScreen(w, h);
    }

    private void keepMoving() {
        boolean moving;
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean up = up(now);
            moving = surfaceReady && (splashStart == 0 ? !up
                    : splashFade != 0 || up || now - splashStart < (long) (BootAnimation.INTRO * 1000));
        }
        if (moving && !ticking) {
            ticking = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    }

    private float splashTime(long now) {
        return Math.min(BootAnimation.INTRO, (now - splashStart) / 1000f);
    }

    private float iosShown(long now) {
        if (!up(now)) {
            splashFade = 0;
            if (splashStart == 0 && now - downSince >= SPLASH_AFTER_MS) splashStart = now;
        } else if (splashStart != 0) {
            if (splashFade == 0 && homeShown(now) && now - splashStart >= (long) (BootAnimation.INTRO * 1000))
                splashFade = now;
            if (splashFade != 0 && now - splashFade >= SPLASH_FADE_MS) splashStart = splashFade = 0;
        }
        return shown(now);
    }

    private boolean homeShown(long now) {
        if (!ready) return true;
        long frames = DisplayLink.frames() + linkFrames;
        if (frames != framesSeen) {
            framesSeen = frames;
            lastFrameAt = now;
            if (firstFrameAt == 0 && frames != framesAtReady) firstFrameAt = now;
        }
        if (firstFrameAt == 0) return now - readyAt >= NO_FRAMES_MS;
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS;
    }

    private boolean up(long now) {
        return connected && (ready || now - connectedAt >= READY_AT_LATEST_MS);
    }

    private float shown(long now) {
        if (splashStart == 0) return up(now) ? 1 : 0;
        return splashFade == 0 ? 0 : Math.min(1, (float) (now - splashFade) / SPLASH_FADE_MS);
    }

    private void drawSplash(Canvas c, float t, float opacity) {
        int saved = opacity < 1 ? c.saveLayerAlpha(screen, (int) (255 * opacity)) : c.save();
        c.drawColor(Color.BLACK);
        float unit = screen.width() * SPLASH_WIDTH / BootAnimation.WIDTH;
        float cy = screen.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2 * unit;
        animation.draw(c, screen.centerX(), cy, unit, t);
        float told = Math.max(0, Math.min(1, (t - BootAnimation.INTRO + 0.6f) / 0.6f));
        if (told > 0) {
            float y = cy + BootAnimation.BOTTOM * unit + screen.width() * 0.14f;
            textPaint.setAlpha((int) (200 * told));
            textPaint.setTextSize(screen.width() * 0.045f);
            c.drawText(status, screen.centerX(), y, textPaint);
            textPaint.setTextSize(screen.width() * 0.03f);
            c.drawText(statusDetail, screen.centerX(), y + screen.width() * 0.07f, textPaint);
        }
        c.restoreToCount(saved);
    }

    @Override
    public void onFrame(int width, int height, ByteBuffer pixels) {
        boolean resized = false;
        synchronized (lock) {
            if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
                frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                resized = true;
            }
            frame.copyPixelsFromBuffer(pixels);
            ++linkFrames;
        }
        if (resized) layoutScreen(getWidth(), getHeight());
        draw();
        if (modeIdle && activeDisplayModeId != 0 && panelOn) {
            post(this::boostDisplayMode);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        removeCallbacks(idleDisplayMode);
        super.onDetachedFromWindow();
    }

    @Override
    public void onPower(boolean on) {
        panelOn = on;
        placeLayer();
        draw();
        refreshGestureExclusion();
        if (on) post(this::boostDisplayMode);
        else post(() -> {
            removeCallbacks(idleDisplayMode);
            setPreferredDisplayMode(0);
        });
    }

    @Override
    public void onRefreshRate(int hz) {
        requestedHz = hz;
        DisplayLink.frameRate(this, hz);
        post(() -> applyDisplayMode(hz));
    }

    private void applyDisplayMode(int hz) {
        Display display = getDisplay();
        if (display == null || !(getContext() instanceof Activity)) return;
        Display.Mode now = display.getMode(), best = null;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() != now.getPhysicalWidth() || m.getPhysicalHeight() != now.getPhysicalHeight())
                continue;
            boolean enough = m.getRefreshRate() > hz - 1, bestEnough = best != null && best.getRefreshRate() > hz - 1;
            if (best == null || (enough && !bestEnough)
                    || (enough == bestEnough && (enough ? m.getRefreshRate() < best.getRefreshRate()
                                                        : m.getRefreshRate() > best.getRefreshRate())))
                best = m;
        }
        if (best == null) return;
        if (Build.VERSION.SDK_INT >= 30 && DisplayLink.LOADED && hz > 60) {
            activeDisplayModeId = best.getModeId();
            if (panelOn) boostDisplayMode();
            else {
                removeCallbacks(idleDisplayMode);
                setPreferredDisplayMode(0);
            }
        } else {
            activeDisplayModeId = 0;
            removeCallbacks(idleDisplayMode);
            setPreferredDisplayMode(best.getModeId());
        }
    }

    private void setPreferredDisplayMode(int modeId) {
        if (!(getContext() instanceof Activity)) return;
        modeIdle = (modeId == 0 && activeDisplayModeId != 0);
        Window window = ((Activity) getContext()).getWindow();
        WindowManager.LayoutParams attrs = window.getAttributes();
        if (attrs.preferredDisplayModeId == modeId) return;
        attrs.preferredDisplayModeId = modeId;
        window.setAttributes(attrs);
    }

    private void boostDisplayMode() {
        if (activeDisplayModeId == 0 || !panelOn) return;
        modeIdle = false;
        setPreferredDisplayMode(activeDisplayModeId);
        lastModeCheckFrames = DisplayLink.frames();
        removeCallbacks(idleDisplayMode);
        postDelayed(idleDisplayMode, IDLE_VRR_MS);
    }

    private void checkIdleDisplayMode() {
        if (activeDisplayModeId == 0) return;
        long now = DisplayLink.frames();
        if (panelOn && now != lastModeCheckFrames) {
            lastModeCheckFrames = now;
            postDelayed(idleDisplayMode, IDLE_VRR_MS);
        } else {
            setPreferredDisplayMode(0);
        }
    }

    @Override
    public void onConnection(PanelLink source, boolean isConnected) {
        synchronized (lock) {
            if (link != source) return;
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            connected = isConnected;
            connectedAt = now;
            if (wasUp) downSince = now;
        }
        if (isConnected) postDelayed(() -> { draw(); keepMoving(); }, READY_AT_LATEST_MS);
        if (!isConnected) {
            java.util.Arrays.fill(pointerOfFinger, -1);
            post(() -> {
                removeCallbacks(idleDisplayMode);
                setPreferredDisplayMode(0);
            });
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    void onReady(boolean isReady) {
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            if (isReady && !ready) {
                readyAt = now;
                framesAtReady = framesSeen = DisplayLink.frames() + linkFrames;
                firstFrameAt = 0;
            }
            ready = isReady;
            if (wasUp && !up(now)) downSince = now;
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    private int fingerOf(int pointerId, boolean assign) {
        for (int f = 0; f < MAX_FINGERS; ++f)
            if (pointerOfFinger[f] == pointerId) return f;
        if (assign)
            for (int f = 0; f < MAX_FINGERS; ++f)
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId;
                    return f;
                }
        return -1;
    }

    private static long timeOf(MotionEvent e) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getEventTimeNanos() : e.getEventTime() * 1000000L;
    }

    private static long timeOf(MotionEvent e, int h) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getHistoricalEventTimeNanos(h) : e.getHistoricalEventTime(h) * 1000000L;
    }

    private void send(long nanos, int finger, int phase, float px, float py) {
        float x, y;
        synchronized (lock) {
            x = (px - screen.left) / screen.width();
            y = (py - screen.top) / screen.height();
        }
        link.touch(nanos, finger, phase, Math.max(0f, Math.min(1f, x)), Math.max(0f, Math.min(1f, y)));
    }

    private static final int SYNTHETIC = -2;
    private static final float BACK_COMMIT_X = 0.6f;
    private static final int BACK_END_STEPS = 4;
    private static final long BACK_END_STEP_MS = 12;
    private int backFinger = -1;
    private boolean backEnding;
    private float backX, backY;

    boolean backStart(float touchX, float touchY) {
        if (!showsIos()) return false;
        boostDisplayMode();
        if (backFinger >= 0) return true;
        int f = fingerOf(SYNTHETIC, true);
        if (f < 0) return true;
        backFinger = f;
        backEnding = false;
        backX = 0f;
        backY = panelY(touchY);
        link.touch(0, f, PanelLink.DOWN, 0f, backY);
        backMove(touchX, touchY);
        return true;
    }

    void backMove(float touchX, float touchY) {
        if (!backHeld() || backEnding) return;
        boostDisplayMode();
        float x;
        synchronized (lock) {
            x = (touchX - screen.left) / screen.width();
        }
        backX = Math.max(0f, Math.min(1f, x));
        backY = panelY(touchY);
        link.touch(0, backFinger, PanelLink.MOVE, backX, backY);
    }

    void backEnd(boolean commit) {
        if (!backHeld() || backEnding) return;
        backEnding = true;
        final int f = backFinger;
        final float from = backX, to = commit ? Math.max(backX, BACK_COMMIT_X) : 0f;
        for (int s = 1; s <= BACK_END_STEPS; ++s) {
            final int step = s;
            postDelayed(() -> {
                if (backFinger != f || !backHeld()) return;
                backX = from + (to - from) * step / BACK_END_STEPS;
                link.touch(0, f, PanelLink.MOVE, backX, backY);
                if (step == BACK_END_STEPS) {
                    link.touch(0, f, PanelLink.UP, backX, backY);
                    pointerOfFinger[f] = -1;
                    backFinger = -1;
                }
            }, s * BACK_END_STEP_MS);
        }
    }

    boolean showsIos() {
        if (link == null || !panelOn || waking) return false;
        synchronized (lock) {
            return connected && splashStart == 0;
        }
    }

    private boolean backHeld() {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1;
        return backFinger >= 0;
    }

    private float panelY(float py) {
        synchronized (lock) {
            return Math.max(0f, Math.min(1f, (py - screen.top) / screen.height()));
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (link == null) return false;
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) DisplayLink.boost();
        synchronized (lock) {
            if (splashStart != 0) {
                if (up(SystemClock.uptimeMillis()) && splashFade == 0 && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis();
                    post(this::keepMoving);
                }
                return true;
            }
        }
        if (action == MotionEvent.ACTION_DOWN && !panelOn) {
            waking = true;
            refreshGestureExclusion();
            link.key(PanelLink.USAGE_POWER, true);
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false;
                refreshGestureExclusion();
                link.key(PanelLink.USAGE_POWER, false);
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                float ny;
                boolean hasScreen;
                synchronized (lock) {
                    hasScreen = screen.height() > 0f;
                    ny = hasScreen ? (e.getY(i) - screen.top) / screen.height() : 1f;
                }
                // Let Android top/bottom system gestures pass through without triggering iOS Control Center, Lock Screen, or Home Bar.
                if (action == MotionEvent.ACTION_DOWN && hasScreen
                        && (ny < TOP_EDGE_GUARD_FRACTION || ny > 1f - BOTTOM_EDGE_GUARD_FRACTION)) {
                    return false;
                }
                boostDisplayMode();
                int f = fingerOf(e.getPointerId(i), true);
                if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, e.getX(i), e.getY(i));
                break;
            }
            case MotionEvent.ACTION_MOVE:
                boostDisplayMode();
                for (int h = 0; h <= e.getHistorySize(); ++h) {
                    boolean last = h == e.getHistorySize();
                    long at = last ? timeOf(e) : timeOf(e, h);
                    for (int i = 0; i < e.getPointerCount(); ++i) {
                        int f = fingerOf(e.getPointerId(i), false);
                        if (f < 0) continue;
                        if (last) send(at, f, PanelLink.MOVE, e.getX(i), e.getY(i));
                        else send(at, f, PanelLink.MOVE, e.getHistoricalX(i, h), e.getHistoricalY(i, h));
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                int f = fingerOf(e.getPointerId(i), false);
                if (f >= 0) {
                    send(timeOf(e), f, PanelLink.UP, e.getX(i), e.getY(i));
                    pointerOfFinger[f] = -1;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); ++i) {
                    int f = fingerOf(e.getPointerId(i), false);
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), e.getY(i));
                        pointerOfFinger[f] = -1;
                    }
                }
                break;
            default:
                break;
        }
        return true;
    }
}
