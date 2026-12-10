package app.smallthingz.reverb.nativeui

import android.graphics.Bitmap
import androidx.annotation.Keep

/** Called only by the shared tile worker, including after UI-hidden retirement. */
internal fun writeReverbGrain(bitmap: Bitmap): Boolean {
    // The NDK alpha flags are unavailable before API 30.
    if (!bitmap.isMutable || !bitmap.isPremultiplied) return false
    return try {
        System.loadLibrary("smallthingz_inspection_jni")
        ReverbGrainJni.fill(bitmap)
    } catch (_: UnsatisfiedLinkError) {
        // Host JVMs can have the inspection adapter without the Android bitmap entry point.
        false
    }
}

@Keep
private object ReverbGrainJni {
    @JvmStatic external fun fill(bitmap: Bitmap): Boolean
}
