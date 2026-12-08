package app.smallthingz.nativecomponents.reverb;

import android.graphics.drawable.Drawable;

/** Package access for tests; no keep, reflection or shipping test hook. */
public final class SwitchMarkInspection {
    public static int diameter(Drawable mark) { return ((ReverbSwitchMark) mark).thumbDiameter(); }
    public static boolean pending(Drawable mark) { return ((ReverbSwitchMark) mark).hasPendingFrame(); }
    public static int left(int travel, double position, boolean rtl) {
        return ReverbSwitchMark.thumbLeft(travel, position, rtl);
    }
    public static float durationScale(android.content.Context context) { return ReverbDurationScale.read(context); }
    private SwitchMarkInspection() {}
}
