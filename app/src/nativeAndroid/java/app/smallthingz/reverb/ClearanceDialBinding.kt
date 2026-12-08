package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDialResources
import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton
import app.smallthingz.nativecomponents.reverb.NativeSettingsCurve

internal val clearanceDialResources = ClearanceDialResources(
    R.string.silence_fit_short, R.string.silence_fit_value, R.string.silence_fit_reset,
    R.id.silence_fit_reset, R.id.native_clearance_label_measure,
    SILENCE_MIN_CLEARANCE_DB, SILENCE_MAX_CLEARANCE_DB, SILENCE_DEFAULT_CLEARANCE_DB,
    reverbTypography,
    R.string.silence_calibrate, R.string.silence_release_to_finish, R.string.common_cancel, R.string.cancel,
)

internal object ReverbCalibrationFaceIds {
    val curve = NativeSettingsCurve.Ids(
        pointValue = R.string.silence_curve_accessibility_value,
        previousId = R.id.silence_curve_previous_point_action,
        previousLabel = R.string.silence_curve_previous_point,
        nextId = R.id.silence_curve_next_point_action,
        nextLabel = R.string.silence_curve_next_point,
        lowerHzId = R.id.silence_curve_lower_frequency_action,
        lowerHzLabel = R.string.silence_curve_lower_frequency,
        higherHzId = R.id.silence_curve_higher_frequency_action,
        higherHzLabel = R.string.silence_curve_higher_frequency,
        lowerDbLabel = R.string.silence_curve_lower_cutoff,
        raiseDbLabel = R.string.silence_curve_raise_cutoff,
    )

    val press = NativeCalibrationPressButton.Ids(
        R.drawable.reverb_icon_close, R.string.silence_sampling, R.string.silence_calibration_hint,
        reverbTypography,
    )
}
