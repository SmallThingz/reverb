package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RoundRectShape;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import java.util.ArrayList;
import java.util.Arrays;
import org.smallthingz.ui.NativeSurfaceMaterial;

/** Retained Android scroll surface for the default anchored-menu recipe in origin/main's native-ui. */
final class NativeAnchoredMenuPanel extends ScrollView {
    private final LinearLayout column;
    private final ArrayList<Button> actions = new ArrayList<>();
    private Runnable dismiss;
    private int dismissKey = KeyEvent.KEYCODE_UNKNOWN;
    private long dismissDownTime;

    NativeAnchoredMenuPanel(Context context, Runnable dismiss) {
        super(context);
        this.dismiss = dismiss;
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, dp(8), 0, dp(8));
        addView(column, new ScrollView.LayoutParams(-1, -2));
        setMinimumWidth(dp(112));
        setClipToOutline(true);
        setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        if (Build.VERSION.SDK_INT >= 29) setForceDarkAllowed(false);
    }

    LinearLayout getColumn() { return column; }
    int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    void addAction(Button button, NativeItem item) {
        actions.add(button);
        button.setTag(item.getId());
        button.setAllCaps(false);
        button.setSingleLine(false);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        button.setMinWidth(dp(112));
        button.setMinHeight(dp(48));
        button.setPaddingRelative(dp(16), dp(8), dp(16), dp(8));
        button.setSelected(item.getChecked());
        button.setStateListAnimator(null);
        button.setBackgroundTintList(null);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(Color.TRANSPARENT),
            null, shape(Color.WHITE, 12)));
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    void bindPalette(boolean dark, Integer flatFill) {
        int fill = flatFill != null ? flatFill : (dark ? 0xff181818 : Color.WHITE);
        Drawable background = shape(fill, 18);
        int alpha = flatFill == null ? NativeSurfaceMaterial.foregroundGrainAlpha(dark) : 0;
        if (alpha != 0) {
            float[] corners = new float[8];
            Arrays.fill(corners, dp(18));
            ShapeDrawable grain = new ShapeDrawable(new RoundRectShape(corners, null, null));
            Paint paint = grain.getPaint();
            paint.setShader(ReverbMaterialBinding.foregroundGrain(this));
            paint.setDither(true);
            paint.setFilterBitmap(true);
            paint.setAlpha(alpha);
            background = new LayerDrawable(new Drawable[]{background, grain});
        }
        setBackground(background);
        int preferred = NativeSurfaceMaterial.color(getContext(), dark, NativeSurfaceMaterial.NEUTRAL_INK);
        int ink = (int) NativeSurfaceMaterial.pageInk(fill, alpha, preferred);
        int tint = (ink & 0xffffff) | 0x26000000;
        for (Button button : actions) {
            button.setTextColor(ink);
            button.setAlpha(button.isEnabled() ? 1f : .5f);
            ((RippleDrawable) button.getBackground()).setColor(ColorStateList.valueOf(tint));
        }
    }

    @Override protected boolean onRequestFocusInDescendants(int direction, Rect previous) {
        if (super.onRequestFocusInDescendants(direction, previous)) return true;
        // Window entry can carry geometry from a caller outside the popup. Retry in
        // the same direction from the panel edge only when no action already has focus.
        return previous != null && getFocusedChild() == null
            && super.onRequestFocusInDescendants(direction, null);
    }

    void focusFirstAction() {
        for (Button row : actions) if (row.isEnabled() && row.requestFocus()) return;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (dismiss == null) return true;
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_ESCAPE || code == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                dismissKey = code;
                dismissDownTime = event.getDownTime();
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                boolean tracked = dismissKey == code && dismissDownTime == event.getDownTime();
                dismissKey = KeyEvent.KEYCODE_UNKNOWN;
                if (tracked && !event.isCanceled()) dismiss.run();
            }
            return true;
        }
        boolean tab = code == KeyEvent.KEYCODE_TAB;
        boolean forward = code == KeyEvent.KEYCODE_DPAD_DOWN || (tab && event.hasNoModifiers());
        boolean reverse = code == KeyEvent.KEYCODE_DPAD_UP || (tab && event.hasModifiers(KeyEvent.META_SHIFT_ON));
        if ((forward || reverse) && (tab || event.hasNoModifiers())) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                int start = actions.indexOf(findFocus());
                if (start < 0 && reverse) start = actions.size();
                for (int step = 1; step <= actions.size(); step++) {
                    int index = start + (forward ? step : -step);
                    if (tab) index = Math.floorMod(index, actions.size());
                    else if (index < 0 || index >= actions.size()) break;
                    Button row = actions.get(index);
                    if (row.isEnabled() && row.requestFocusFromTouch()) break;
                }
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (dismiss != null) {
            info.setDismissable(true);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS);
        }
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (action == AccessibilityNodeInfo.ACTION_DISMISS && dismiss != null) {
            dismiss.run();
            return true;
        }
        return super.performAccessibilityAction(action, args);
    }

    void retire() {
        dismiss = null;
        for (Button row : actions) {
            row.setOnClickListener(null);
            row.setEnabled(false);
            row.setClickable(false);
        }
    }
}
