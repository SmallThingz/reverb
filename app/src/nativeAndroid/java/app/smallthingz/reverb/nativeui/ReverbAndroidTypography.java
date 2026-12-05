package app.smallthingz.reverb.nativeui;

import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.LineHeightSpan;
import android.util.TypedValue;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.Keep;
import app.smallthingz.nativecomponents.reverb.PlayerTimestampMeasure;
import app.smallthingz.nativecomponents.reverb.TypographyJni;
import app.smallthingz.reverb.R;

/** TextView binding for the typography roles used by the native window. */
@Keep
public final class ReverbAndroidTypography {
    enum Role {
        HEADLINE_SMALL(24, 32, 400, 0, true),
        TITLE_LARGE(22, 28, 700, 0, false),
        TITLE_MEDIUM(16, 24, 500, 0, false),
        TITLE_SMALL(14, 20, 500, .1f, true),
        BODY_LARGE(16, 24, 400, 0, false),
        BODY_MEDIUM(14, 20, 400, 0, false),
        PLAYER_TIMESTAMP(12, 16, 400, 0, false, Typeface.MONOSPACE),
        LABEL_LARGE(14, 20, 600, .1f, false),
        ONBOARDING_FOOTER_LABEL(14, 20, 600, .1f, true);

        final float size, height, tracking;
        final int weight;
        final boolean centered, trimEdges;
        final Typeface family;

        Role(float size, float height, int weight, float tracking, boolean inherited) {
            this(size, height, weight, tracking, inherited, inherited ? Typeface.SANS_SERIF : Typeface.DEFAULT);
        }

        Role(float size, float height, int weight, float tracking, boolean inherited, Typeface family) {
            this.size = size;
            this.height = height;
            this.weight = weight;
            this.tracking = tracking;
            centered = inherited;
            trimEdges = !inherited;
            this.family = family;
        }

        Metrics resolve(Scale scale) {
            float pixels = scale.spToPixels(size);
            float leading = scale.fontScale() > 1.05f
                    ? height / scale.pixelsToSp(pixels) * pixels : scale.spToPixels(height);
            return new Metrics(pixels, leading, pixels == 0 ? 0 : scale.spToPixels(tracking) / pixels);
        }
    }

    interface Scale {
        float fontScale();
        float spToPixels(float value);
        float pixelsToSp(float value);
    }

    static final class Metrics {
        final float size, height, tracking;
        Metrics(float size, float height, float tracking) {
            this.size = size;
            this.height = height;
            this.tracking = tracking;
        }
    }

    private static Role role(String kind) {
        switch (kind) {
            case "title": return Role.TITLE_LARGE;
            case "heading": return Role.TITLE_MEDIUM;
            case "choice": return Role.TITLE_SMALL;
            case "onboarding-footer": return Role.ONBOARDING_FOOTER_LABEL;
            case "library-player-time":
            case "library-trim-interval": return Role.PLAYER_TIMESTAMP;
            case "library-trim-heading":
            case "button":
            case "library-recording": return Role.LABEL_LARGE;
            case "text": return Role.BODY_MEDIUM;
            default: return Role.BODY_LARGE;
        }
    }

    private static final class Binding {
        final Role role;
        final float density, fontScale;
        final Leading leading;

        Binding(TextView view, Role role, float density, float fontScale) {
            this.role = role;
            this.density = density;
            this.fontScale = fontScale;
            Metrics metrics = role.resolve(new Scale() {
                public float fontScale() { return fontScale; }
                public float spToPixels(float value) { return TypographyJni.convert(value, density, fontScale, false); }
                public float pixelsToSp(float value) { return TypographyJni.convert(value, density, fontScale, true); }
            });
            view.setTypeface(Typeface.create(role.family, role.weight, false));
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, metrics.size);
            view.setLetterSpacing(metrics.tracking);
            view.setIncludeFontPadding(false);
            leading = new Leading(metrics.height, role.centered, role.trimEdges);
        }
    }

    // Line-height distribution follows main's NativeEditorTextMetrics (AndroidX LineHeightStyleSpan).
    static final class Leading implements LineHeightSpan {
        private final int requested;
        private final boolean centered, trim;
        Leading(float height, boolean centered, boolean trim) {
            requested = (int) Math.ceil(height);
            this.centered = centered;
            this.trim = trim;
        }
        @Override public void chooseHeight(CharSequence text, int start, int end, int spanStartVertical,
                                           int lineHeight, Paint.FontMetricsInt metrics) {
            int original = metrics.descent - metrics.ascent;
            if (original <= 0) return;
            int difference = requested - original;
            float top = centered ? .5f : Math.abs((float) metrics.ascent) / original;
            int descent = metrics.descent + (int) Math.ceil(difference * (difference <= 0 ? top : 1f - top));
            if (!trim || start != 0) metrics.ascent = descent - requested;
            if (!trim || end != text.length()) metrics.descent = descent;
        }
    }

    private static final PlayerTimestampMeasure.Binder TIMESTAMP_BINDER =
            view -> bind(view, Role.PLAYER_TIMESTAMP);

    public static long measureTimestamp(FrameLayout plane, String text, int width, boolean rtl) {
        return PlayerTimestampMeasure.measure(plane, text, width, rtl, R.id.native_timestamp_measure, TIMESTAMP_BINDER);
    }

    public static void refreshPlayerTimestamp(TextView view) {
        Binding binding = (Binding) view.getTag(R.id.native_text_binding);
        if (binding != null && binding.role == Role.PLAYER_TIMESTAMP) bind(view, Role.PLAYER_TIMESTAMP);
    }

    public static void bindAboutLabels(TextView name, TextView version) {
        bind(name, Role.HEADLINE_SMALL);
        bind(version, Role.BODY_MEDIUM);
    }

    static void bind(TextView view, String kind) {
        bind(view, role(kind));
    }

    private static void bind(TextView view, Role role) {
        float density = view.getResources().getDisplayMetrics().density;
        float fontScale = view.getResources().getConfiguration().fontScale;
        Binding binding = (Binding) view.getTag(R.id.native_text_binding);
        CharSequence text = view.getText();
        if (binding == null || binding.role != role || binding.density != density || binding.fontScale != fontScale) {
            if (binding != null && text instanceof Spannable) ((Spannable) text).removeSpan(binding.leading);
            binding = new Binding(view, role, density, fontScale);
            view.setTag(R.id.native_text_binding, binding);
        }
        // External edits retain the Editable, selection and composing spans. A freshly rebound
        // read-only label may instead arrive as an ordinary String from the native text node.
        if (text instanceof Spannable) {
            Spannable editable = (Spannable) text;
            if (editable.getSpanStart(binding.leading) != 0 || editable.getSpanEnd(binding.leading) != text.length())
                editable.setSpan(binding.leading, 0, text.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        } else {
            SpannableString styled = new SpannableString(text);
            styled.setSpan(binding.leading, 0, text.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
            view.setText(styled, TextView.BufferType.SPANNABLE);
        }
    }

    private ReverbAndroidTypography() {}
}
