package app.smallthingz.reverb

import android.net.Uri
import android.os.Bundle
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContracts
import androidx.savedstate.SavedStateRegistry

private const val MAIN = "native_main_saveable"
private const val DRAFT = "native_onboarding_draft"
private const val VIEWPORT = "native_onboarding_viewport"
private const val DIRECTORY = "native_settings_directory_result_key"
internal const val NATIVE_SCREEN_STATES = "android_native_screen_states"
internal const val NATIVE_ROUTES = "android_native_routes"

private fun Bundle?.fields(vararg keys: String): Bundle = this?.let { source ->
    Bundle(source).apply { keySet().toList().filterNot { it in keys }.forEach(::remove) }
} ?: Bundle()

/** Call once after super.onCreate, before constructing screens or registering result callbacks. */
internal fun migratedNativeScreenStates(registry: SavedStateRegistry, saved: Bundle?): Bundle? {
    if (saved?.containsKey(NATIVE_SCREEN_STATES) == true) return saved.getBundle(NATIVE_SCREEN_STATES)?.let(::Bundle)
    val restored = restoreReleased012SavedUi(
        registry, NativeMainScreenSavedState.fromBundle(saved?.getBundle(MAIN)),
        saved?.containsKey(MAIN) == true, saved?.getString(DIRECTORY),
        saved?.containsKey(DIRECTORY) == true, saved?.containsKey(DRAFT) == true,
        null, saved?.containsKey(VIEWPORT) == true,
    )
    val main = restored.main?.toBundle()
    val onboarding = saved.fields(DRAFT, VIEWPORT, "microphone_permission_requested",
        "storage_permission_requested", "recovery_permission_requested", "notification_permission_requested",
        "notification_permission_pending", "native_onboarding_permission_attempts",
        "native_onboarding_permission_pending", "native_onboarding_battery_left_foreground",
        "native_onboarding_permission_settings_review", "native_onboarding_permission_settings_left_foreground")
    restored.onboardingDraft?.let { values ->
        onboarding.putBundle(DRAFT, Bundle().apply { values.forEach { (k, v) -> putBoolean(k, v) } })
    }
    restored.onboardingViewport?.let {
        onboarding.putBundle(VIEWPORT, Bundle().apply {
            putInt("page", it.page)
            putFloat("offset", it.offsetFraction)
            putIntArray("vertical", it.verticalPositions.toIntArray())
        })
    }
    onboarding.getBundle(VIEWPORT)?.let { onboarding.putInt("step", it.getInt("page").coerceIn(0, 2)) }
    val settings = main.fields("settings_position", "buffer_target").apply {
        restored.main?.settingsDraft?.let { putSerializable("draft", ArrayList(it)) }
        restored.main?.directoryPicker?.takeIf { picker ->
            // SettingsDirectoryPickerState.restore indexes all four slots directly.
            picker.size == 4 && picker[0] is Boolean && picker[1] is Boolean &&
                picker[2] is Boolean && picker[3] is String &&
                (picker[1] == false || !restored.directoryResultKey.isNullOrBlank())
        }?.let { putSerializable("picker", ArrayList(it)) }
        val tile = restored.main?.tileEditor?.takeIf { QuickSettingsTileEditorTarget.restoreDraft(it) != null }
        if (tile != null) {
            putSerializable("tile", ArrayList(tile))
            putString("section", "tiles")
        } else if ((getSerializable("picker") as? List<*>)?.get(1) == true) {
            putString("section", "storage")
        } else if (ReverbService.BufferSlot.entries.any { it.storageCode.toInt() == getInt("buffer_target", -1) }) {
            putString("section", "retention")
        }
    }
    restored.directoryResultKey?.takeIf { it.isNotBlank() }?.let { settings.putString(DIRECTORY, it) }
    val library = main.fields("library_position")
    return Bundle().apply {
        fun screen(route: String, state: Bundle) {
            if (!state.isEmpty) putBundle(route, state)
        }
        screen("onboarding", onboarding)
        restored.main?.selectedBufferCode?.let { code ->
            ReverbService.BufferSlot.entries.firstOrNull { it.storageCode.toInt() == code }?.let { slot ->
                screen("home", Bundle().apply { putByte("buffer", slot.storageCode) })
            }
        }
        screen("settings", settings)
        screen("library", library)
        screen("incidents", main.fields("incidents_position"))
        screen("about", main.fields("about_scroll"))
        if (main != null) putStringArrayList(NATIVE_ROUTES, arrayListOf("home").apply {
            for (route in listOf("library", "settings", "incidents", "about")) {
                if (main.getBoolean(route)) add(route)
            }
        })
    }.takeUnless { it.isEmpty }
}

@Suppress("DEPRECATION")
internal fun migratedNativeRoutes(saved: Bundle?, states: Bundle?): List<String>? {
    val source = if (saved?.containsKey(NATIVE_ROUTES) == true) saved else states
    val raw = source?.get(NATIVE_ROUTES) as? List<*> ?: return null
    return raw.map { it as? String ?: return null }
}

/** Settings calls this after installing its restored owner, and unregisters on destruction.
 * Keep the original key in Settings.saveState while that picker is outstanding. */
@Suppress("DEPRECATION")
internal fun registerMigratedDirectoryResult(
    registry: ActivityResultRegistry,
    settings: Bundle?,
    receive: (Uri?) -> Unit,
): ActivityResultLauncher<Uri?>? {
    val key = settings?.getString(DIRECTORY) ?: return null
    val picker = settings.getSerializable("picker") as? List<*> ?: return null
    if (picker.getOrNull(1) != true) return null
    return registry.register(key, ActivityResultContracts.OpenDocumentTree(), receive)
}
