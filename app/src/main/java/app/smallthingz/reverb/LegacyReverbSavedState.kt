package app.smallthingz.reverb

import app.smallthingz.reverb.nativeui.NativeLibrarySavedScrollPosition
import app.smallthingz.reverb.nativeui.NativeListSavedPosition
import app.smallthingz.reverb.nativeui.SettingsListSavedPosition
import java.util.UUID

/** Fixed keys derived from the published 3e16f8d APK, not from the renamed QA renderer. */
internal object Released012SavedUiKeys {
    const val ROOT_REGISTRY = "SaveableStateRegistry:-1"
    const val MAIN = "12yje4gxvitua"
    const val SETTINGS = "-eyaoidljb495"
    const val ONBOARDING = "1gsfs1w2f79p1"
    const val ONBOARDING_SCROLL = "eyp6nl39l1ig"
    const val CAPTURE = "-x054okhhwefm"
    const val ABOUT_ID = "-eyaka9qcu04x"
    const val ABOUT_SCROLL = "-10hrid7x1ppih"
    const val INCIDENTS = "-h1ef73a0fn2b"
    const val LIBRARY_LIST = "9bedv091amy9"
    const val LIBRARY_EMPTY = "-jqtks9ihe1uc"
}

private val RELEASED_GROUP_KEYS = with(Released012SavedUiKeys) {
    arrayOf(MAIN, SETTINGS, CAPTURE, INCIDENTS, LIBRARY_LIST, LIBRARY_EMPTY,
        ABOUT_ID, ABOUT_SCROLL, ONBOARDING, ONBOARDING_SCROLL)
}

internal data class LegacySavedUiRejection(val key: String, val slot: Int?, val reason: String)

internal data class LegacyReverbSavedState(
    val main: NativeMainScreenSavedState?,
    val directoryResultKey: String?,
    val onboardingDraft: Map<String, Boolean>?,
    val onboardingViewport: NativeOnboardingViewportSavedState?,
    /** Only examined keys occur here; null removes an entirely consumed group. */
    val remainingGroups: Map<String, List<Any?>?>,
    val remainingAboutGroups: Map<String, List<Any?>?>,
    val rejections: List<LegacySavedUiRejection>,
)

/**
 * Reads only the released provider identities and ordered saver payloads. No jobs, permission
 * state, durable configuration, or registry request-code internals cross this UI-only boundary.
 */
internal fun decodeReleased012SavedUi(
    read: (String) -> Any?,
    nativeMain: NativeMainScreenSavedState?,
    nativeMainPresent: Boolean,
    nativeDirectoryResultKey: String?,
    nativeDirectoryKeyPresent: Boolean,
    nativeOnboardingDraftPresent: Boolean = false,
    nativeOnboardingViewport: NativeOnboardingViewportSavedState? = null,
    nativeOnboardingViewportPresent: Boolean = false,
    readAboutScroll: (UUID) -> Any? = { null },
): LegacyReverbSavedState {
    val rejected = ArrayList<LegacySavedUiRejection>()
    val remaining = LinkedHashMap<String, List<Any?>?>()
    val remainingAbout = LinkedHashMap<String, List<Any?>?>()
    val groups = arrayOfNulls<LegacyProviderGroup>(RELEASED_GROUP_KEYS.size)
    val fields = arrayOfNulls<Any>(26)
    val flags = (if (nativeMainPresent) 1 else 0) or (if (nativeDirectoryKeyPresent) 2 else 0) or
        (if (nativeOnboardingDraftPresent) 4 else 0) or (if (nativeOnboardingViewportPresent) 8 else 0)
    val restored = LibraryRouter.restoreReleasedUi(flags) { op, args ->
        val group = args and 15
        val slot = (args ushr 4) and 15
        val column = args ushr 8
        val current = groups[group]
        when (op) {
            0 -> {
                val source = if (group == 7) { _: String -> readAboutScroll(fields[25] as UUID) } else read
                groups[group] = legacyProviderGroup(RELEASED_GROUP_KEYS[group], slot, source, rejected)
                if (groups[group] != null) 1 else 0
            }
            1, 2 -> {
                val owner = checkNotNull(current)
                val value = if (op == 1) owner.value(slot) { decodeLegacyField(column, it) }
                    else owner.peek(slot)?.let { decodeLegacyField(column, it) }
                fields[column] = value
                if (value != null) 1 else 0
            }
            3 -> { checkNotNull(current).consume(slot); 0 }
            4 -> {
                val reason = if (group == 1) "Directory transaction and launcher identity must restore together"
                    else "Expected the released Dialog UUID object"
                checkNotNull(current).rejectPresent(slot, reason)
                0
            }
            5 -> { checkNotNull(current).saveRemainder(if (group == 7) remainingAbout else remaining); 0 }
            else -> error("Invalid released UI effect")
        }
    }
    val directory = restored and 2 != 0
    val main = if (restored and 1 == 0) nativeMain else NativeMainScreenSavedState(
        navigation = NativeMainSavedNavigation(fields[0] == true, fields[1] as? Int ?: -1,
            fields[2] == true, fields[3] == true, fields[4] == true),
        selectedBufferCode = fields[10] as? Int,
        aboutScrollPosition = fields[14] as? Int,
        settingsDraft = restoredSavedList(fields[8]),
        directoryPicker = if (directory) restoredSavedList(fields[6]) else null,
        tileEditor = restoredSavedList(fields[7]),
        settingsPosition = fields[5] as? SettingsListSavedPosition,
        libraryPosition = if (restored and 16 == 0) null else
            NativeLibrarySavedScrollPosition(fields[12] as? NativeListSavedPosition, fields[13] as? Int),
        incidentsPosition = fields[11] as? NativeListSavedPosition,
    )
    val draft = if (restored and 4 == 0) null else LinkedHashMap<String, Boolean>().apply {
        arrayOf("one_shot", "looping", "original_compression", "original_silence", "compression", "silence")
            .forEachIndexed { index, key -> (fields[16 + index] as? Boolean)?.let { put(key, it) } }
    }
    val viewport = if (restored and 8 == 0) nativeOnboardingViewport else {
        val pager = fields[15] as? Pair<*, *>
        NativeOnboardingViewportSavedState(pager?.first as? Int ?: 0, pager?.second as? Float ?: 0f,
            (22..24).map { fields[it] as? Int ?: 0 })
    }
    return LegacyReverbSavedState(main, if (directory) fields[9] as String else nativeDirectoryResultKey,
        draft, viewport, remaining, remainingAbout, rejected)
}

private fun decodeLegacyField(column: Int, raw: Any): Any? = when (column) {
    0, 2, 3, 4, in 16..21 -> released012StateValue(raw) as? Boolean
    1 -> released012StateValue(raw) as? Int
    5, 11, 12 -> (raw as? List<*>)?.takeIf { it.size == 2 && it[0] is Int && it[1] is Int }?.let {
        if (column == 5) SettingsListSavedPosition(it[0] as Int, it[1] as Int)
        else NativeListSavedPosition(it[0] as Int, it[1] as Int)
    }
    6 -> primitiveSavedList(raw)?.takeIf {
        it.size == 4 && it[0] is Boolean && it[1] is Boolean && it[2] is Boolean && it[3] is String
    }
    7 -> primitiveSavedList(raw)?.takeIf { QuickSettingsTileEditorTarget.restoreDraft(it) != null }
    8 -> primitiveSavedList(raw)?.takeIf { SettingsUiDraft.restore(it) != null }
    9 -> raw as? String
    10 -> (released012StateValue(raw) as? ReverbService.BufferSlot)?.storageCode?.toInt()
    13, 14, in 22..24 -> raw as? Int
    15 -> (raw as? List<*>)?.takeIf { it.size == 3 && it[0] is Int && it[1] is Float && it[2] is Int }?.let {
        val page = it[0] as Int
        val offset = it[1] as Float
        if (page in 0..2 && offset in -.5f.. .5f) page to offset else null
    }
    25 -> raw as? UUID
    else -> error("Invalid released UI column")
}

@Suppress("UNCHECKED_CAST") // Only columns 6..8 store these already validated lists.
private fun restoredSavedList(value: Any?): List<Any>? = value as? List<Any>

private fun primitiveSavedList(value: Any?): List<Any>? {
    val list = value as? List<*> ?: return null
    if (list.any { it !is Int && it !is Long && it !is Boolean && it !is String }) return null
    @Suppress("UNCHECKED_CAST")
    return list as List<Any>
}

/** Null placeholders are provider positions, never a reason to compact the list. */
private class LegacyProviderGroup(
    private val key: String,
    private val values: List<*>,
    private val rejected: MutableList<LegacySavedUiRejection>,
) {
    private val remaining = values.toMutableList()
    private var consumed = false

    fun peek(slot: Int): Any? = values[slot]

    fun consume(slot: Int) {
        remaining[slot] = null
        consumed = true
    }

    fun <T : Any> value(slot: Int, decode: (Any) -> T?): T? {
        val raw = values[slot]
        if (raw == null) {
            consume(slot)
            return null
        }
        val result = decode(raw)
        if (result != null) consume(slot)
        else rejected += LegacySavedUiRejection(key, slot, "Unexpected released saver payload")
        return result
    }

    fun rejectPresent(slot: Int, reason: String) {
        if (values[slot] == null) consume(slot)
        else rejected += LegacySavedUiRejection(key, slot, reason)
    }

    fun saveRemainder(destination: MutableMap<String, List<Any?>?>) {
        if (consumed) destination[key] = remaining.takeUnless { it.all { value -> value == null } }
    }
}

private fun legacyProviderGroup(
    key: String,
    size: Int,
    read: (String) -> Any?,
    rejected: MutableList<LegacySavedUiRejection>,
): LegacyProviderGroup? {
    val raw = read(key) ?: return null
    val values = raw as? List<*>
    if (values == null || values.size != size) {
        rejected += LegacySavedUiRejection(key, null, "Unexpected released provider count or list")
        return null
    }
    return LegacyProviderGroup(key, values, rejected)
}
