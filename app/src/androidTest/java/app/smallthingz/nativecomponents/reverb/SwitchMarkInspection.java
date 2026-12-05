package app.smallthingz.nativecomponents.reverb;

import android.graphics.drawable.Drawable;

/** Package access for tests; no keep, reflection or shipping test hook. */
public final class SwitchMarkInspection {
    public static int diameter(Drawable mark) { return ((ReverbSwitchMark) mark).thumbDiameter(); }
    private SwitchMarkInspection() {}
}
