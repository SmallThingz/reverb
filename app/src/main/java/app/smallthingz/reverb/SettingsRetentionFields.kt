package app.smallthingz.reverb

private const val PLATFORM_DECIMAL = -2L

internal fun settingsRetentionInput(size: Boolean, raw: String): Long =
    LibraryRouter.retentionInput(size, raw).let { parsed ->
        if (parsed != PLATFORM_DECIMAL) parsed
        else parseRetentionSizeMib(raw)?.takeIf { it >= 0.0 }?.let { LibraryRouter.retentionAmount(size, it) } ?: -1L
    }

/** Current immutable text identity and Rust's parsed amount for each of the four fields. */
internal class SettingsRetentionFields(
    private val parse: (Boolean, String) -> Long = ::settingsRetentionInput,
) {
    private val text = arrayOfNulls<String>(4)
    private val values = LongArray(4)

    fun amount(size: Boolean, first: Boolean, raw: String): Long {
        val index = (if (size) 2 else 0) + (if (first) 0 else 1)
        if (text[index] !== raw) {
            values[index] = parse(size, raw)
            text[index] = raw
        }
        return values[index]
    }
}

internal fun SettingsRetentionFields?.read(size: Boolean, first: Boolean, raw: String): Long =
    this?.amount(size, first, raw) ?: settingsRetentionInput(size, raw)
