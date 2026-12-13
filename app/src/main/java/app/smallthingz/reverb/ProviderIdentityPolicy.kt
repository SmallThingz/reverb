package app.smallthingz.reverb

/** Wire identity, not provider ownership. Android storage and descriptor checks stay outside. */
internal object ProviderIdentityPolicy {
    init { System.loadLibrary("reverb_file_move") }

    const val MATCH = 0
    const val SAME_OBJECT = 1
    const val REVISION_SOURCE_CHANGED = 2
    const val LEGACY_UPGRADE = 3
    const val INCOMPATIBLE = 4

    external fun compare(operation: Int, before: String, after: String): Boolean
    external fun valid(raw: String): Boolean
    external fun documentId(raw: String): Long
}
