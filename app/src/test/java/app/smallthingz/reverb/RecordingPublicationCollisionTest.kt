package app.smallthingz.reverb

import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPublicationCollisionTest {
    @Test fun renameRollbackCollisionKeepsBothObjectsAndUsesOneVisibleStem() {
        val dir = Files.createTempDirectory("rename-rollback-").toFile()
        try {
            val original = File(dir, "original.FLAC").apply { writeBytes(byteArrayOf(1)) }
            val visible = File(dir, "target.FLAC").apply { writeBytes(byteArrayOf(2)) }
            val targets = mutableListOf<File>()
            var suppressedAt = -1
            val protected = preserveUnexpectedRenameTarget(original, visible, original.name,
                onUnexpectedMovedFile = { _, _ -> suppressedAt = targets.size; false },
                moveFile = { from, to ->
                    targets += to
                    if (targets.size == 2) throw FileAlreadyExistsException(to.path)
                    moveOwnedTestFile(from, to)
                })
            assertTrue(protected)
            assertEquals(0, suppressedAt)
            assertEquals(3, targets.size)
            assertEquals(original, targets.first())
            assertTrue(targets[1].name.startsWith("recovered-rename-race-"))
            assertEquals(targets[1].name.removeSuffix(".FLAC") + "-1.FLAC", targets[2].name)
            assertArrayEquals(byteArrayOf(1), original.readBytes())
            assertArrayEquals(byteArrayOf(2), targets[2].readBytes())
            assertFalse(visible.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun ambiguousRollbackCollisionKeepsReusedSourceAndMovesToHiddenCopy() {
        val dir = Files.createTempDirectory("publish-rollback-").toFile()
        try {
            val name = "clip.wav"
            val staged = File(dir, stagingOutputName(name, "initial")).apply { writeBytes(byteArrayOf(7)) }
            val fingerprint = StableOutputFingerprint(staged.inputStream().use(::sha256), "stat:1:2:3:4:5", null)
            val error = IOException("lost move acknowledgement")
            val targets = mutableListOf<File>()
            var suppressedAt = -1
            val failure = runCatching {
                publishStagedFile(staged, name, fingerprint,
                    onUnexpectedPublishedFile = { _, _ -> suppressedAt = targets.size; true },
                    moveFile = { from, to ->
                        moveOwnedTestFile(from, to)
                        from.writeBytes(byteArrayOf(9))
                        throw error
                    },
                    recoveryMove = { from, to ->
                        targets += to
                        if (targets.size == 2) throw FileAlreadyExistsException(to.path)
                        moveOwnedTestFile(from, to)
                    },
                    readFingerprint = { fingerprint })
            }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(0, suppressedAt)
            assertEquals(3, targets.size)
            assertEquals(staged, targets.first())
            for (target in targets.drop(1)) assertTrue(isDurableSaveCopyStagingName(target.name, name))
            assertArrayEquals(byteArrayOf(9), staged.readBytes())
            assertArrayEquals(byteArrayOf(7), targets[2].readBytes())
            assertFalse(File(dir, name).exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun danglingFinalNamePublishesAlternateWithoutChangingSourceOrLink() {
        val parent = File("build/tmp/recording-publication-collision").apply { mkdirs() }
        val directory = Files.createTempDirectory(parent.toPath(), "dangling-").toFile()
        try {
            val bytes = byteArrayOf(9, 8, 7, 6, 5)
            val original = File(directory, "source.wav").apply { writeBytes(bytes) }
            val staged = File(directory, stagingOutputName("clip.wav", "collision-test")).apply {
                writeBytes(original.readBytes())
            }
            val collision = File(directory, "clip.wav")
            val linkTarget = File("missing-target.wav").toPath()
            Files.createSymbolicLink(collision.toPath(), linkTarget)
            assertFalse(collision.exists())
            assertTrue(Files.isSymbolicLink(collision.toPath()))
            var moveAttempts = 0

            val published = publishStagedFile(staged, "clip.wav", moveFile = { source, destination ->
                // Fail the old implementation without leaving a spinning test worker behind.
                check(++moveAttempts <= 2) { "Publication repeated the occupied dangling-link name" }
                Files.move(source.toPath(), destination.toPath())
            }).file

            assertEquals(1, moveAttempts)
            assertEquals("clip (2).wav", published.name)
            assertArrayEquals(bytes, published.readBytes())
            assertArrayEquals(bytes, original.readBytes())
            assertFalse(staged.exists())
            assertFalse(File(directory, linkTarget.toString()).exists())
            assertTrue(Files.isSymbolicLink(collision.toPath()))
            assertEquals(linkTarget, Files.readSymbolicLink(collision.toPath()))
        } finally {
            directory.deleteRecursively()
        }
    }
}
