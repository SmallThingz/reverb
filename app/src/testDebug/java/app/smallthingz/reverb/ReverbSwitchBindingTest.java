package app.smallthingz.reverb;

import app.smallthingz.nativecomponents.reverb.SwitchMarkInspection;
import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding;
import android.app.Activity;
import android.animation.ValueAnimator;
import android.content.ContentResolver;
import android.content.Context;
import android.provider.Settings;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.view.View;
import android.widget.CheckedTextView;
import android.widget.FrameLayout;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class ReverbSwitchBindingTest {
    // Local Robolectric resolver only. These tests do not establish linkage on a device.
    @Test @Config(sdk = {28, 32}, application = android.app.Application.class)
    public void configuredScaleIsNumericAndReadAgainOnTheSameContext() {
        Context context = RuntimeEnvironment.getApplication();
        ContentResolver resolver = context.getContentResolver();
        String key = Settings.Global.ANIMATOR_DURATION_SCALE;
        String prior = Settings.Global.getString(resolver, key);
        try {
            Settings.Global.putString(resolver, key, null);
            assertNull(Settings.Global.getString(resolver, key));
            assertEquals(1f, SwitchMarkInspection.durationScale(context), 0f);
            for (float scale : new float[]{0f, .5f, 2f}) {
                assertTrue(Settings.Global.putFloat(resolver, key, scale));
                assertEquals(scale, SwitchMarkInspection.durationScale(context), 0f);
            }
        } finally {
            Settings.Global.putString(resolver, key, prior);
        }
    }

    @Test @Config(sdk = 33, application = android.app.Application.class)
    public void publicAnimatorGetterWinsOverDifferentConfiguredScale() {
        Context context = RuntimeEnvironment.getApplication();
        ContentResolver resolver = context.getContentResolver();
        String key = Settings.Global.ANIMATOR_DURATION_SCALE;
        String prior = Settings.Global.getString(resolver, key);
        float framework = ValueAnimator.getDurationScale();
        float other = framework == .5f ? 2f : .5f;
        try {
            assertTrue(Settings.Global.putFloat(resolver, key, other));
            assertEquals(other, Settings.Global.getFloat(resolver, key, -1f), 0f);
            assertEquals(framework, ValueAnimator.getDurationScale(), 0f);
            assertEquals(framework, SwitchMarkInspection.durationScale(context), 0f);
        } finally {
            Settings.Global.putString(resolver, key, prior);
        }
    }

    @Test public void rowOwnsRippleAndRoleWhileThumbSizeSurvivesStateAndThemeChanges() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        CheckedTextView row = new CheckedTextView(activity);
        Bitmap tile = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        for (boolean dark : new boolean[]{false, true}) {
            for (boolean checked : new boolean[]{false, true}) {
                row.setChecked(checked);
                ReverbWindowBootstrapKt.getReverbSwitchBinding().bind(row, 1.375f, checked, true, dark ? 1 : 2, checked ? 3 : 4, 5, 6, tile, dark ? 128 : 51);
                Drawable mark = row.getCheckMarkDrawable();
                assertEquals(33, SwitchMarkInspection.diameter(mark));
                assertEquals(72, mark.getIntrinsicWidth());
                assertEquals(44, mark.getIntrinsicHeight());
                assertTrue(row.getBackground() instanceof RippleDrawable);
                assertEquals("android.widget.Switch", row.createAccessibilityNodeInfo().getClassName());
                assertEquals(checked, row.createAccessibilityNodeInfo().isChecked());
                assertFalse(SwitchMarkInspection.pending(mark));
            }
        }
        FrameLayout root = new FrameLayout(activity);
        activity.setContentView(root);
        root.addView(row);
        Drawable mark = row.getCheckMarkDrawable();
        Object ripple = row.getBackground();
        ReverbWindowBootstrapKt.getReverbSwitchBinding().bind(row, 1.375f, false, true, 1, 3, 5, 6, tile, 128);
        assertSame(mark, row.getCheckMarkDrawable());
        assertSame(ripple, row.getBackground());
        root.removeView(row);
        assertFalse(SwitchMarkInspection.pending(mark));
    }

    private static <T> void assertCollected(WeakReference<T> weak, ReferenceQueue<T> retired)
            throws InterruptedException {
        for (int attempt = 0; attempt < 30; attempt++) {
            System.gc();
            if (retired.remove(100) == weak) return;
        }
        fail("An idle renderer still owns the released object");
    }

    private static WeakReference<CheckedTextView> removeSwitch(FrameLayout parent,
            ReferenceQueue<CheckedTextView> retired, Drawable[] keepMark) {
        CheckedTextView row = new CheckedTextView(parent.getContext());
        parent.addView(row);
        Bitmap tile = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        ReverbWindowBootstrapKt.getReverbSwitchBinding().bind(row, 1, false, true, 1, 2, 3, 4, tile, 51);
        keepMark[0] = row.getCheckMarkDrawable();
        ReverbWindowBootstrapKt.getReverbSwitchBinding().bind(row, 1, true, true, 1, 2, 3, 4, tile, 51);
        parent.removeView(row);
        return new WeakReference<>(row, retired);
    }

    @Test public void detachedSwitchDropsItsFrameAndCanReleaseItsRow() throws InterruptedException {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout root = new FrameLayout(activity);
        activity.setContentView(root);
        ReferenceQueue<CheckedTextView> retired = new ReferenceQueue<>();
        Drawable[] mark = new Drawable[1];
        WeakReference<CheckedTextView> row = removeSwitch(root, retired, mark);
        assertCollected(row, retired);
        assertFalse(SwitchMarkInspection.pending(mark[0]));
    }

    private static WeakReference<Bitmap> mountGrain(View first, View second, ReferenceQueue<Bitmap> retired) {
        Bitmap tile = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888);
        ReverbMaterialBinding.publishGrain(tile);
        ShapeDrawable page = (ShapeDrawable) ReverbMaterialBinding.grainLayer(tile, 56, 0, 0);
        first.setBackground(new ReverbMaterialBinding(new Drawable[]{page}, 1, 2, 3, 1));
        ShapeDrawable field = new ShapeDrawable();
        field.getPaint().setShader(ReverbMaterialBinding.foregroundGrain(second));
        second.setBackground(new ReverbMaterialBinding(new Drawable[]{field}, 1, 2, 3, 1));
        assertSame(page.getPaint().getShader(), field.getPaint().getShader());
        ShapeDrawable status = (ShapeDrawable) ReverbMaterialBinding.grainLayer(tile, 255, 339, 891);
        assertNotSame(status.getPaint().getShader(), field.getPaint().getShader());
        return new WeakReference<>(tile, retired);
    }

    @Test public void lastMaterialReleasesFourMiBTileWhileTheHostsStayAlive() throws InterruptedException {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        View first = new View(activity), second = new View(activity);
        ReferenceQueue<Bitmap> retired = new ReferenceQueue<>();
        WeakReference<Bitmap> tile = mountGrain(first, second, retired);
        ReverbMaterialBinding.release(first);
        System.gc();
        assertNotNull(tile.get());
        assertSame(tile.get(), ReverbMaterialBinding.cachedGrain());
        ReverbMaterialBinding.release(second);
        assertCollected(tile, retired);
        assertNull(ReverbMaterialBinding.cachedGrain());
        assertNull(first.getBackground());
        assertNull(second.getBackground());
    }

    @Test public void materialCacheBelongsToTheInstalledViewAndDrawable() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        View first = new View(activity), second = new View(activity);
        first.setBackground(new ReverbMaterialBinding(new ColorDrawable[]{new ColorDrawable(1)}, 1, 2, 3, 1));
        assertTrue(ReverbMaterialBinding.matches(first, 1, 2, 3, 1));
        assertFalse(ReverbMaterialBinding.matches(second, 1, 2, 3, 1));
        assertFalse(ReverbMaterialBinding.matches(first, 1, 2, 3, 2));
        first.setBackground(new ColorDrawable(1));
        assertFalse(ReverbMaterialBinding.matches(first, 1, 2, 3, 1));
        ReverbMaterialBinding.release(first);
        assertTrue(first.getBackground() instanceof ColorDrawable);
    }
}
