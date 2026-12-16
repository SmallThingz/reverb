package app.smallthingz.reverb

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeLibraryInfoPolicyTest {
    @Test fun leasePlansMatchTheReleasedExpandedJobOwnership() {
        for (wire in 0..255) {
            val phase = wire and 15
            val closed = phase and 2 != 0
            val resolved = phase and 1 != 0
            val expanded = wire and 16 != 0
            val active = expanded && wire and 32 != 0
            val same = wire and 64 != 0
            val registered = wire and 128 != 0
            val cancel = if (registered) 32 else 0
            val change = expanded && !same
            val mode = when {
                active -> 8
                expanded -> 4
                else -> 0
            }
            val retire = if (change || phase and 12 != mode) 512 else 0
            val current = (phase and 3) or mode
            fun dispatch(event: Int) = LibraryRouter.route(0x4c490000 or event, wire)
            val bind = when {
                closed -> phase
                change -> (current and 1.inv()) or retire or 16 or cancel or 64 or (if (active) 128 else 0)
                !active -> current or retire or cancel
                resolved || registered -> current or retire
                else -> current or retire or 128
            }
            assertEquals(bind, dispatch(0))
            assertEquals((phase and 3) or 512 or cancel, dispatch(1))
            assertEquals(if (closed) phase else ((phase and 1) or 2 or 512 or cancel), dispatch(2))
            assertEquals(if (phase and 14 == 8 && registered && same) (phase or 1 or 256) else phase, dispatch(3))
        }
    }

    @Test fun exactLocalAndDocumentDisplayPathsRetainSlashAndUtf16Rules() {
        val root = "Android/data/synthetic/files/Music/Reverb"
        val app = "App Storage/Reverb"
        val primary = "Shared Storage"
        val home = "Documents"
        fun append(base: String, tail: String): String = tail.trim('/').let { if (it.isEmpty()) base else "$base/$it" }
        fun sourceFile(input: String, appRoot: String): String {
            val normalized = input.replace('\\', '/')
            val parent = appRoot.replace('\\', '/').trimEnd('/')
            return if (normalized == parent || normalized.startsWith("$parent/"))
                append(app, normalized.removePrefix(parent).trimStart('/').replace('\\', '/').trim('/'))
            else normalized
        }
        fun sourceDocument(input: String): String? {
            val value = input.takeIf { it.isNotBlank() } ?: return null
            val colon = value.indexOf(':')
            if (colon <= 0) return value
            val volume = value.substring(0, colon)
            val relative = value.substring(colon + 1).trim('/')
            val candidate = relative.replace('\\', '/').trim('/')
            if (candidate == root || candidate.startsWith("$root/")) {
                return append(app, candidate.removePrefix(root).trimStart('/').replace('\\', '/').trim('/'))
            }
            val label = when {
                volume.equals("primary", ignoreCase = true) -> primary
                volume.equals("home", ignoreCase = true) -> home
                else -> "Volume $volume"
            }
            return append(label, relative)
        }
        fun native(input: String, fileRoot: String?): String? {
            val plan = LibraryRouter.infoPathPlan(fileRoot != null, input, fileRoot ?: root)
            val position = plan.toInt()
            val kind = (plan ushr 32).toInt()
            val label = when (kind) {
                0 -> return null
                1 -> return input
                2 -> ""
                3 -> app
                4 -> primary
                5 -> home
                6 -> "Volume ${input.substring(0, position - 1)}"
                else -> error("Unexpected path plan $plan")
            }
            return LibraryRouter.infoPathText(kind, position, input, label)
        }
        val leaf = listOf("", "x.wav", "😀.wav", "\uD800\uDC01.wav", "\uD800.wav", "\uDC01", "a".repeat(1800),
            "\\b\\c/", ":b:c", "\u0000", "//just/slashes///", "other/", "///temp")
        val apps = listOf(root, "$root///", root.replace('/', '\\'), "$root-extra", "/", "\\",
            "//root/is/root//", "\\root\\is\\root\\")
        for (appRoot in apps) for (suffix in leaf) {
            for (path in listOf(suffix, "$appRoot/$suffix", "$appRoot\\$suffix", "$appRoot-x/$suffix", "/$appRoot/$suffix")) {
                assertEquals(sourceFile(path, appRoot), native(path, appRoot))
            }
        }
        val volumes = listOf("", "primary", "PRIMARY", "pr\u0130mary", "pr\u0131mary", "home", "HOME", "nøne", "\uD800")
        for (suffix in leaf) for (volume in volumes) {
            for (path in listOf(suffix, "$volume:$suffix", "$volume:$root/$suffix",
                "$volume://${root.replace('/', '\\')}\\$suffix", "$volume:$root-nope/$suffix")) {
                assertEquals(sourceDocument(path), native(path, null))
            }
        }
        for (unit in Char.MIN_VALUE..Char.MAX_VALUE) {
            val c = unit.toString()
            if (c.isBlank()) assertEquals(null, native(c, null))
            for (volume in listOf("pr${c}mary", "h${c}me")) {
                val path = "$volume:/fixture"
                assertEquals(sourceDocument(path), native(path, null))
            }
        }
        for (base in leaf) for (name in leaf) {
            val stripped = base.trimEnd('/')
            val tree = if (stripped == name || stripped.endsWith("/$name")) stripped else "$stripped/$name"
            assertEquals(tree, LibraryRouter.infoPathText(7, 0, base, name))
            assertEquals("$base/$name", LibraryRouter.infoPathText(8, 0, name, base))
        }
    }
}
