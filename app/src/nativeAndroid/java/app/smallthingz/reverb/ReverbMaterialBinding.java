package app.smallthingz.reverb;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.RectShape;
import android.graphics.drawable.Drawable;
import java.lang.ref.WeakReference;
import android.graphics.drawable.LayerDrawable;
import android.view.View;

/** The recipe belongs to its installed drawable. Replacing the background retires both. */
final class ReverbMaterialBinding extends LayerDrawable {
    // Called exclusively by the UI-thread renderer. Mounted BitmapDrawables own the tile.
    private static WeakReference<Bitmap> grain = new WeakReference<>(null);
    private static WeakReference<BitmapShader> foreground = new WeakReference<>(null);

    static Bitmap cachedGrain() { return grain.get(); }
    static void publishGrain(Bitmap bitmap) {
        grain = new WeakReference<>(bitmap);
        foreground.clear();
    }

    /** UI thread. Foreground surfaces use the page's unshifted tile, including on a cold preview. */
    static BitmapShader foregroundGrain(View owner) {
        BitmapShader shader = foreground.get();
        if (shader != null) return shader;
        // A cold page obtains the tile through the same Rust generator and keeps it live
        // until we take the zero-phase shader. No install on the host is required.
        LayerDrawable page = (LayerDrawable) windowEdge(owner, false, false);
        ShapeDrawable layer = (ShapeDrawable) page.getDrawable(1);
        return (BitmapShader) layer.getPaint().getShader();
    }

    /** Caller owns this drawable until stop/detach. Request on the UI thread. */
    static Drawable windowEdge(View contextHost, boolean dark, boolean status) {
        ReverbAndroidRuntime.ensureLoaded();
        return nativeWindowEdge(contextHost, dark, status, contextHost.getResources().getDisplayMetrics().density);
    }

    private static native Drawable nativeWindowEdge(View host, boolean dark, boolean status, float density);

    static Drawable grainLayer(Bitmap bitmap, int alpha, int x, int y) {
        boolean share = x == 0 && y == 0 && bitmap == cachedGrain();
        BitmapShader shader = share ? foreground.get() : null;
        if (shader == null) {
            shader = new BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            if (share) foreground = new WeakReference<>(shader);
        }
        if (x != 0 || y != 0) {
            Matrix phase = new Matrix();
            phase.setTranslate(x, y);
            shader.setLocalMatrix(phase);
        }
        ShapeDrawable layer = new ShapeDrawable(new RectShape());
        layer.getPaint().setShader(shader);
        layer.getPaint().setFilterBitmap(true);
        layer.getPaint().setDither(true);
        // Keep drawable opacity at 255 so ShapeDrawable preserves the exact paint coverage.
        layer.getPaint().setAlpha(alpha);
        return layer;
    }

    static void release(View view) {
        if (view.getBackground() instanceof ReverbMaterialBinding) {
            view.setBackground(null);
            view.setClipToOutline(false);
        }
    }

    private final int fill, edge, material;
    private final float density;

    ReverbMaterialBinding(Drawable[] layers, int fill, int edge, int material, float density) {
        super(layers);
        this.fill = fill;
        this.edge = edge;
        this.material = material;
        this.density = density;
    }

    static boolean matches(View view, int fill, int edge, int material, float density) {
        Drawable installed = view.getBackground();
        if (!(installed instanceof ReverbMaterialBinding)) return false;
        ReverbMaterialBinding key = (ReverbMaterialBinding) installed;
        return fill == key.fill && edge == key.edge && material == key.material && density == key.density;
    }
}
