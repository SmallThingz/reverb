package app.smallthingz.reverb.nativeui;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.widget.EditText;
import androidx.annotation.Keep;
import app.smallthingz.reverb.R;

/** Read the active window's Settings dimensions and apply Android editor visuals. */
@Keep
final class ReverbSettingsAppearance {
    static void bindEditor(EditText editor, int accent) {
        float width = editor.getResources().getDimension(R.dimen.native_editor_cursor_width);
        int alpha = editor.getResources().getInteger(R.integer.native_editor_selection_alpha);
        bindEditor(editor, accent, width, alpha);
    }

    static void bindEditor(EditText editor, int accent, float width, int alpha) {
        int selection = (accent & 0xffffff) | (alpha << 24);
        if (editor.getHighlightColor() != selection) editor.setHighlightColor(selection);
        if (Build.VERSION.SDK_INT >= 29) {
            int pixels = Math.max(1, (int) width);
            Drawable previous = editor.getTextCursorDrawable();
            if (previous instanceof Cursor && ((Cursor) previous).accent == accent
                    && previous.getIntrinsicWidth() == pixels) return;
            editor.setTextCursorDrawable(new Cursor(accent, pixels));
        }
    }

    private static final class Cursor extends GradientDrawable {
        final int accent;

        Cursor(int accent, int pixels) {
            this.accent = accent;
            setColor(accent);
            setSize(pixels, -1);
        }
    }

    private ReverbSettingsAppearance() {}
}
