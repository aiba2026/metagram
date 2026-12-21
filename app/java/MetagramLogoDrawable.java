package org.telegram.ui.Components;

import android.animation.ValueAnimator;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;

/**
 * The animated Metagram wordmark.
 *
 * Stage 1: the plain text "Metagram".
 * Stage 2: the letter M turns (spins and shrinks) into the logo symbol.
 * Stage 3: the symbol slides to the left while the M comes back out of it and the other letters
 *          move into their places, which gives the full logo.
 *
 * Every change takes STAGE_MS. After a stage ends the drawable waits PAUSE_MS before the next one starts;
 * tapping the logo (see MetagramLogoView) starts the next stage right away.
 * The bitmap is a white shape on a transparent background, the colour comes from setColorFilter.
 */
public class MetagramLogoDrawable extends Drawable {

    /** how long each change takes */
    public static final long STAGE_MS = 4000;
    /** how long the logo rests between two changes */
    public static final long PAUSE_MS = 2 * 60 * 1000;

    // sprite sheet: 560 x 94 px; x ranges of the symbol and of each letter group
    private static final float SRC_W = 560f;
    private static final float SRC_H = 94f;
    private static final float[][] PARTS = {
            {2, 125},     // 0 symbol
            {152, 219},   // 1 M
            {226, 269},   // 2 e
            {272, 307},   // 3 t
            {310, 355},   // 4 a
            {363, 407},   // 5 g
            {413, 489},   // 6 r+a (they touch)
            {498, 559},   // 7 m
    };
    private static final int SYMBOL = 0;
    private static final int LETTER_M = 1;

    // horizontal shift of the letters (relative to the finished logo) in the first two stages
    private static final float SHIFT_TEXT = -75.5f;   // stage 1: the word "Metagram" is centred
    private static final float SHIFT_SYMBOL = -47.5f; // stage 2: symbol + "etagram" is centred
    private static final float SYMBOL_CX_STAGE2 = 110f;
    private static final float SYMBOL_CX_FINAL = 63.5f;

    private static Bitmap sheet;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect src = new Rect();
    private final RectF dst = new RectF();

    private int stage;            // 0 = text, 1 = symbol in place of the M, 2 = finished logo
    private float progress = -1f; // progress of the running change, -1 when resting
    private ValueAnimator animator;
    private Runnable invalidator;
    private boolean started;
    private boolean released;

    private final Runnable nextStage = this::advance;

    public MetagramLogoDrawable() {
        if (sheet == null) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inScaled = false;
            sheet = BitmapFactory.decodeResource(ApplicationLoader.applicationContext.getResources(), R.drawable.metagram_title, o);
        }
    }

    public void setInvalidator(@Nullable Runnable r) {
        invalidator = r;
    }

    /** Starts the timer: after PAUSE_MS the first change begins. */
    public void start() {
        if (started || released) {
            return;
        }
        started = true;
        scheduleNext();
    }

    public void stop() {
        released = true;
        started = false;
        AndroidUtilities.cancelRunOnUIThread(nextStage);
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    /** Starts the next change now (used when the logo is tapped). Once finished, a tap replays from the start. */
    public void advance() {
        if (released || animator != null) {
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(nextStage);
        if (stage >= 2) {
            stage = 0;
            progress = -1f;
            changed();
            scheduleNext();
            return;
        }
        final ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
        animator = a;
        a.setDuration(STAGE_MS);
        a.addUpdateListener(v -> {
            progress = (float) v.getAnimatedValue();
            changed();
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (animator != a) {
                    return;
                }
                animator = null;
                stage++;
                progress = -1f;
                changed();
                scheduleNext();
            }
        });
        a.start();
    }

    private void scheduleNext() {
        if (released || !started) {
            return;
        }
        AndroidUtilities.cancelRunOnUIThread(nextStage);
        if (stage < 2) {
            AndroidUtilities.runOnUIThread(nextStage, PAUSE_MS);
        }
    }

    private void changed() {
        invalidateSelf();
        if (invalidator != null) {
            invalidator.run();
        }
    }

    // ------------------------------------------------------------------ easing

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /** t mapped into the window [from, to] and clamped to 0..1 */
    private static float win(float t, float from, float to) {
        return clamp((t - from) / (to - from));
    }

    private static float easeOutCubic(float t) {
        float u = 1f - t;
        return 1f - u * u * u;
    }

    private static float easeInCubic(float t) {
        return t * t * t;
    }

    private static float easeInOutCubic(float t) {
        return t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f;
    }

    private static float easeOutBack(float t) {
        final float c1 = 1.9f;
        final float c3 = c1 + 1f;
        float u = t - 1f;
        return 1f + c3 * u * u * u + c1 * u * u;
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    // ------------------------------------------------------------------ drawing

    @Override
    public void draw(@NonNull Canvas canvas) {
        if (sheet == null) {
            return;
        }
        Rect b = getBounds();
        if (b.width() <= 0 || b.height() <= 0) {
            return;
        }
        final float scale = Math.min(b.width() / SRC_W, b.height() / SRC_H);
        final float ox = b.left + (b.width() - SRC_W * scale) / 2f;
        final float oy = b.top + (b.height() - SRC_H * scale) / 2f;

        int phase;
        float t;
        if (progress >= 0f) {
            phase = stage;
            t = progress;
        } else if (stage == 0) {
            phase = 0;
            t = 0f;
        } else if (stage == 1) {
            phase = 1;
            t = 0f;
        } else {
            phase = 1;
            t = 1f;
        }

        if (phase == 0) {
            drawFirstChange(canvas, t, scale, ox, oy);
        } else {
            drawSecondChange(canvas, t, scale, ox, oy);
        }
    }

    /** text "Metagram"  ->  symbol + "etagram": the M spins away while the symbol spins in. */
    private void drawFirstChange(Canvas c, float t, float scale, float ox, float oy) {
        // the other letters make room, one after the other
        for (int i = 2; i < PARTS.length; i++) {
            float local = win(t, 0.18f + (i - 2) * 0.05f, 0.80f + (i - 2) * 0.03f);
            float dx = lerp(SHIFT_TEXT, SHIFT_SYMBOL, easeOutBack(local));
            drawPart(c, i, (PARTS[i][0] + PARTS[i][1]) / 2f + dx, 1f, 0f, 1f, scale, ox, oy);
        }
        // the M: shrinks, spins and fades
        float mOut = easeInCubic(win(t, 0f, 0.5f));
        float mx = (PARTS[LETTER_M][0] + PARTS[LETTER_M][1]) / 2f + SHIFT_TEXT;
        if (mOut < 1f) {
            drawPart(c, LETTER_M, mx, 1f - mOut, -150f * mOut, 1f - mOut * 0.9f, scale, ox, oy);
        }
        // the symbol: grows with a little bounce and spins to its place
        float sIn = win(t, 0.28f, 1f);
        if (sIn > 0f) {
            float grow = easeOutBack(sIn);
            float spin = (1f - easeOutCubic(sIn)) * 240f;
            drawPart(c, SYMBOL, SYMBOL_CX_STAGE2, Math.min(1f, sIn * 3f), spin, grow, scale, ox, oy);
        }
    }

    /** symbol + "etagram"  ->  the finished logo: the symbol slides left, the M comes out of it. */
    private void drawSecondChange(Canvas c, float t, float scale, float ox, float oy) {
        // letters e..m glide to their final places with a small stagger and bounce
        for (int i = 2; i < PARTS.length; i++) {
            float local = win(t, 0.05f + (i - 2) * 0.04f, 0.78f + (i - 2) * 0.035f);
            float dx = lerp(SHIFT_SYMBOL, 0f, easeOutBack(local));
            drawPart(c, i, (PARTS[i][0] + PARTS[i][1]) / 2f + dx, 1f, 0f, 1f, scale, ox, oy);
        }
        // the M leaves the symbol and drops into its place
        float mIn = win(t, 0.22f, 0.95f);
        if (mIn > 0f) {
            float fx = (PARTS[LETTER_M][0] + PARTS[LETTER_M][1]) / 2f;
            float x = lerp(SYMBOL_CX_STAGE2 + 10f, fx, easeOutCubic(mIn));
            float s = lerp(0.2f, 1f, easeOutBack(mIn));
            float rot = (1f - easeOutCubic(mIn)) * -120f;
            drawPart(c, LETTER_M, x, Math.min(1f, mIn * 3f), rot, s, scale, ox, oy);
        }
        // the symbol slides to the left edge and pulses once when it arrives
        float slide = easeInOutCubic(win(t, 0f, 0.62f));
        float sx = lerp(SYMBOL_CX_STAGE2, SYMBOL_CX_FINAL, slide);
        float pulse = 1f + 0.12f * (float) Math.sin(Math.PI * win(t, 0.5f, 0.9f));
        drawPart(c, SYMBOL, sx, 1f, 0f, pulse, scale, ox, oy);
    }

    /** Draws one piece of the sprite sheet, centred on source x = cx, with alpha, rotation (degrees) and scale. */
    private void drawPart(Canvas c, int part, float cx, float alpha, float rotation, float s, float scale, float ox, float oy) {
        if (alpha <= 0f || s <= 0f) {
            return;
        }
        float l = PARTS[part][0];
        float r = PARTS[part][1];
        src.set((int) l, 0, (int) Math.ceil(r), (int) SRC_H);
        float w = (r - l) * scale;
        float h = SRC_H * scale;
        dst.set(-w / 2f, -h / 2f, w / 2f, h / 2f);
        int saved = c.save();
        c.translate(ox + cx * scale, oy + SRC_H * scale / 2f);
        c.rotate(rotation);
        c.scale(s, s);
        paint.setAlpha((int) (clamp(alpha) * 255f * globalAlpha / 255f));
        c.drawBitmap(sheet, src, dst, paint);
        c.restoreToCount(saved);
    }

    private int globalAlpha = 255;

    @Override
    public void setAlpha(int alpha) {
        globalAlpha = alpha;
        changed();
    }

    @Override
    public void setColorFilter(@Nullable ColorFilter colorFilter) {
        paint.setColorFilter(colorFilter);
        changed();
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }

    @Override
    public int getIntrinsicWidth() {
        return (int) SRC_W;
    }

    @Override
    public int getIntrinsicHeight() {
        return (int) SRC_H;
    }
}
