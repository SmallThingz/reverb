package app.smallthingz.reverb;

import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Shader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import android.view.Choreographer;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.CheckedTextView;

/** Decorative check mark. The mounted row owns input, focus and the checked state. */
final class ReverbSwitchMark extends Drawable implements Choreographer.FrameCallback, View.OnAttachStateChangeListener {
    private static final long COLOR_NS = 160_000_000;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint grain = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG | Paint.FILTER_BITMAP_FLAG);
    private Bitmap tile;
    private final Choreographer frames = Choreographer.getInstance();
    private final int[] current = new int[3], from = new int[3], to = new int[3];
    private final ReverbSwitchSpring spring = new ReverbSwitchSpring(0);
    private final RippleDrawable ripple;
    private float density;
    private int width, height, thumb, ink;
    private boolean rtl, initialized, posted, modelEnabled;
    private double colorTime = COLOR_NS;
    private long lastTime;

    private ReverbSwitchMark(int ink) {
        this.ink = ink;
        ripple = new RippleDrawable(rippleColors(ink), null, new ColorDrawable(-1));
    }

    private static ColorStateList rippleColors(int ink) {
        return ColorStateList.valueOf(0x1f000000 | (ink & 0xffffff));
    }

    private static boolean enabledForInput(CheckedTextView row) {
        return row.isEnabled() && row.getCheckMarkDrawable() instanceof ReverbSwitchMark
                && ((ReverbSwitchMark) row.getCheckMarkDrawable()).modelEnabled;
    }

    private static final View.AccessibilityDelegate SWITCH_ROLE = new View.AccessibilityDelegate() {
        @Override public void onInitializeAccessibilityNodeInfo(View view, AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(view, info);
            info.setClassName("android.widget.Switch");
            info.setCheckable(true);
            boolean checked = ((CheckedTextView) view).isChecked();
            info.setChecked(checked);
            if (!enabledForInput((CheckedTextView) view)) {
                info.setEnabled(false);
                info.setClickable(false);
                info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
            }
            AccessibilityNodeInfoCompat node = AccessibilityNodeInfoCompat.wrap(info);
            node.setRoleDescription(view.getResources().getString(R.string.switch_role));
            node.setStateDescription(view.getResources().getString(checked ? R.string.state_on : R.string.state_off));
        }

        @Override public boolean performAccessibilityAction(View view, int action, Bundle args) {
            if (action == AccessibilityNodeInfo.ACTION_CLICK && (!view.isAttachedToWindow() || !enabledForInput((CheckedTextView) view))) {
                return false;
            }
            return super.performAccessibilityAction(view, action, args);
        }

        @Override public void onInitializeAccessibilityEvent(View view, AccessibilityEvent event) {
            super.onInitializeAccessibilityEvent(view, event);
            event.setClassName("android.widget.Switch");
            event.setChecked(((CheckedTextView) view).isChecked());
        }
    };

    static void bind(CheckedTextView row, float density, boolean checked, boolean enabled, int track, int thumb,
                     int border, int ink, Bitmap tile, int grainAlpha) {
        Drawable installed = row.getCheckMarkDrawable();
        ReverbSwitchMark mark;
        if (installed instanceof ReverbSwitchMark) {
            mark = (ReverbSwitchMark) installed;
        } else {
            mark = new ReverbSwitchMark(ink);
            row.setCheckMarkTintList(null);
            row.setBackgroundTintList(null);
            row.setBackground(mark.ripple);
            row.setAccessibilityDelegate(SWITCH_ROLE);
            row.addOnAttachStateChangeListener(mark);
        }
        if (mark.tile != tile) {
            mark.tile = tile;
            mark.grain.setShader(new BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT));
        }
        mark.grain.setAlpha(grainAlpha);
        mark.modelEnabled = enabled;
        if (!mark.modelEnabled) {
            row.cancelPendingInputEvents();
            row.setPressed(false);
        }
        boolean resized = mark.density != density;
        mark.update(row, density, checked, track, thumb, border, ink);
        // CheckedTextView caches the intrinsic width when the check mark is assigned.
        if (resized) row.setCheckMarkDrawable(mark);
    }

    private void update(CheckedTextView row, float scale, boolean checked, int track, int knob, int border, int nextInk) {
        boolean resized = density != scale;
        density = scale;
        width = Math.round(52 * scale);
        height = Math.round(32 * scale);
        thumb = ReverbSwitchSpring.thumbPixels(scale);
        rtl = row.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        if (ink != nextInk) {
            ink = nextInk;
            ripple.setColor(rippleColors(ink));
        }
        double end = (checked ? 24 : 4) * scale;
        boolean animate = initialized && row.isAttachedToWindow() && row.isShown()
                && ValueAnimator.getDurationScale() > 0;
        long now = System.nanoTime();
        if (posted) sample(now);
        if (!animate || resized) spring.snap(end);
        else spring.retarget(end);
        if (to[0] != track || to[1] != knob || to[2] != border || !initialized) {
            System.arraycopy(current, 0, from, 0, 3);
            to[0] = track; to[1] = knob; to[2] = border;
            colorTime = 0;
        }
        if (!animate) finish();
        initialized = true;
        lastTime = now;
        invalidateSelf();
        if (!posted && (spring.running || colorTime < COLOR_NS)) {
            frames.postFrameCallback(this);
            posted = true;
        }
    }

    private void sample(long now) {
        float scale = ValueAnimator.getDurationScale();
        if (!(scale > 0)) { finish(); return; }
        double ns = ReverbSwitchSpring.playNanos(now - lastTime, scale);
        lastTime = Math.max(lastTime, now);
        spring.advance(ns * 1e-9);
        if (colorTime < COLOR_NS) {
            colorTime = Math.min(COLOR_NS, colorTime + ns);
            if (colorTime == COLOR_NS) System.arraycopy(to, 0, current, 0, 3);
            else {
                ReverbAndroidRuntime.ensureLoaded();
                for (int i = 0; i < current.length; i++) {
                    current[i] = sampleColor(from[i], to[i], (long) colorTime);
                }
            }
        }
    }

    private static native int sampleColor(int from, int to, long playTime);

    private void finish() {
        if (posted) frames.removeFrameCallback(this);
        posted = false;
        spring.snap(spring.target);
        colorTime = COLOR_NS;
        System.arraycopy(to, 0, current, 0, 3);
    }

    @Override public void doFrame(long now) {
        posted = false;
        Drawable.Callback callback = getCallback();
        if (!(callback instanceof View) || !((View) callback).isShown()) finish();
        else sample(now);
        invalidateSelf();
        if (spring.running || colorTime < COLOR_NS) {
            posted = true;
            frames.postFrameCallback(this);
        }
    }

    boolean hasPendingFrame() { return posted; }
    int thumbDiameter() { return thumb; }

    @Override public void onViewDetachedFromWindow(View view) {
        view.cancelPendingInputEvents();
        view.setPressed(false);
        finish();
    }
    @Override public void onViewAttachedToWindow(View view) {}
    @Override public boolean onLayoutDirectionChanged(int direction) {
        rtl = direction == View.LAYOUT_DIRECTION_RTL;
        invalidateSelf();
        return true;
    }
    @Override public int getIntrinsicWidth() { return width; }
    @Override public int getIntrinsicHeight() { return height; }
    @Override public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        int save = canvas.save();
        try {
            canvas.translate(bounds.left, bounds.top);
            float radius = height / 2f;
            paint.setColor(current[0]);
            canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
            canvas.drawRoundRect(0, 0, width, height, radius, radius, grain);

            int left = ReverbSwitchSpring.thumbLeft(width - thumb, spring.position, rtl);
            int top = Math.round((height - thumb) / 2f);
            float r = thumb / 2f;
            paint.setColor(current[1]);
            canvas.drawRoundRect(left, top, left + thumb, top + thumb, r, r, paint);
            canvas.drawRoundRect(left, top, left + thumb, top + thumb, r, r, grain);

            if ((current[2] >>> 24) != 0) {
                float stroke = Math.min(density, radius), inset = stroke / 2;
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(stroke);
                paint.setColor(current[2]);
                canvas.drawRoundRect(inset, inset, width - inset, height - inset,
                        radius - inset, radius - inset, paint);
                paint.setStyle(Paint.Style.FILL);
            }
        } finally {
            canvas.restoreToCount(save);
        }
    }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter filter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
