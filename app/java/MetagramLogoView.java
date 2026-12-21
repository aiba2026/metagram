package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.view.View;

/** Shows the animated Metagram wordmark (see MetagramLogoDrawable). Tap it to start the next change at once. */
public class MetagramLogoView extends View {

    private final MetagramLogoDrawable drawable = new MetagramLogoDrawable();

    public MetagramLogoView(Context context, int color) {
        super(context);
        drawable.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        drawable.setInvalidator(this::invalidate);
        setOnClickListener(v -> drawable.advance());
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        drawable.setBounds(0, 0, w, h);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        drawable.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        drawable.stop();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        drawable.draw(canvas);
    }
}
