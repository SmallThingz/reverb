package app.smallthingz.reverb

import android.content.Context
import app.smallthingz.nativecomponents.reverb.isIgnoringBatteryOptimizations as platformIsIgnoringBatteryOptimizations
import app.smallthingz.nativecomponents.reverb.openBatteryOptimizationReview as platformOpenBatteryOptimizationReview

// Source links for the unmodified released Activity and generated Settings oracle.
internal fun isIgnoringBatteryOptimizations(context: Context): Boolean = platformIsIgnoringBatteryOptimizations(context)
internal fun openBatteryOptimizationReview(context: Context): Boolean = platformOpenBatteryOptimizationReview(context)
