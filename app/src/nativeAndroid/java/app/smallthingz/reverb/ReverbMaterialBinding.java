package app.smallthingz.reverb;

import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import java.lang.ref.WeakReference;
import android.graphics.drawable.LayerDrawable;
import android.view.View;

/** The recipe belongs to its installed drawable. Replacing the background retires both. */
final class ReverbMaterialBinding extends LayerDrawable {
    // Called exclusively by the UI-thread renderer. Mounted BitmapDrawables own the tile.
    private static WeakReference<Bitmap> grain = new WeakReference<>(null);

    static Bitmap cachedGrain() { return grain.get(); }
    static void publishGrain(Bitmap bitmap) { grain = new WeakReference<>(bitmap); }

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
