package app.smallthingz.reverb

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentDialog
import app.smallthingz.nativecomponents.reverb.NativeAboutBackdrop
import app.smallthingz.nativecomponents.reverb.NativeAboutScreen

private val aboutIds = NativeAboutScreen.Ids(
    R.style.NativeAboutLight, R.style.NativeAboutDark, R.id.about_scroll, R.id.about_name,
    R.id.about_version, R.id.about_error, R.id.about_repository, R.id.about_handle,
    R.string.about_version, R.layout.native_about_sheet, R.drawable.ic_github,
    R.string.native_about_title, R.string.github_repo,
)

internal fun createNativeAboutScreen(
    host: NativeScreenHost,
    launchIntent: (Intent) -> Unit = host.activity::startActivity,
    dialogFactory: ((Int) -> ComponentDialog)? = null,
): NativeAboutScreen<NativePage> = NativeAboutScreen(
    { host.activity }, { host.effectiveDark }, aboutIds, { reverbTypography },
    { version ->
        NativePage(host.activity.getString(R.string.native_about_title), listOf(
            NativeItem("identity", host.activity.getString(R.string.app_name), version.value, kind = "heading"),
            NativeItem("repository", host.activity.getString(R.string.github_repo), "SmallThingz/reverb"),
            NativeItem("nav:back", host.activity.getString(R.string.close)),
        ))
    }, launchIntent, dialogFactory,
)

internal fun restoreNativeAboutBackdrop(state: Bundle?): NativeAboutBackdrop<NativePage>? =
    NativeAboutBackdrop.restore(state,
        { id, label, value, kind, enabled, checked -> NativeItem(id, label, value, kind, enabled, checked) },
        { title, items -> NativePage(title, items) },
    )
