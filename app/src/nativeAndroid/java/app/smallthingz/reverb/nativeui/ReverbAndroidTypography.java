package app.smallthingz.reverb.nativeui;

import android.widget.FrameLayout;
import android.widget.TextView;
import app.smallthingz.nativecomponents.reverb.TextViewTypography;
import app.smallthingz.reverb.R;

/** Resource namespace and existing Android entry points; typography lives in the supplier. */
public final class ReverbAndroidTypography {
    private static final TextViewTypography PORT =
            new TextViewTypography(R.id.native_text_binding, R.id.native_timestamp_measure,
                    R.dimen.native_editor_cursor_width, R.integer.native_editor_selection_alpha);

    public static TextViewTypography port() { return PORT; }

    public static long measureTimestamp(FrameLayout plane, String text, int width, boolean rtl) {
        return PORT.measureTimestamp(plane, text, width, rtl);
    }

    public static void refreshPlayerTimestamp(TextView view) {
        PORT.refreshPlayerTimestamp(view);
    }

    public static void bindAboutLabels(TextView name, TextView version) {
        PORT.bindRole(name, TextViewTypography.HEADLINE);
        PORT.bindRole(version, TextViewTypography.BODY_MEDIUM);
    }

    static void bind(TextView view, String kind) {
        PORT.bindKind(view, kind);
    }

    private ReverbAndroidTypography() {}
}
