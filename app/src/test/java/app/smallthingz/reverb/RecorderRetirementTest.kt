package app.smallthingz.reverb

import app.smallthingz.reverb.CapturePolicy.SaveProgress as Progress
import app.smallthingz.reverb.CapturePolicy.SaveStep as Step
import org.junit.Assert.*
import org.junit.Test

class RecorderRetirementTest {
    @Test fun replayNeverRewritesAnAlreadyPublishedOutputAndAlwaysReprovesCompletion() {
        val prefixes = mapOf(
            DurableSaveStage.WRITING to listOf(Step.RESET, Step.WRITE, Step.PUBLISH),
            DurableSaveStage.QUEUED to listOf(Step.WRITE, Step.PUBLISH),
            DurableSaveStage.VERIFIED to listOf(Step.PUBLISH),
            DurableSaveStage.PUBLISHING to listOf(Step.REPLAY),
            DurableSaveStage.PUBLISHED to emptyList(),
            DurableSaveStage.COMPLETE to emptyList(),
        )
        for (initial in DurableSaveStage.entries) for (changed in listOf(false, true)) {
            val prefix = prefixes[initial]
            if (prefix == null) {
                assertEquals(Step.INVALID, Step.BEGIN.next(initial.code))
                continue
            }
            val expected = prefix + listOf(Step.CATALOG, Step.COMMIT, Step.PROVE) +
                (if (changed) listOf(Step.REBIND) else emptyList()) +
                listOf(Step.UNSUPPRESS, Step.UNMARK, Step.UNPIN, Step.RETIRE)
            var stage = initial
            var next = Step.BEGIN.next(stage.code)
            for (action in expected) {
                assertEquals(action, next)
                stage = when (action) {
                    Step.RESET -> DurableSaveStage.QUEUED
                    Step.WRITE -> DurableSaveStage.VERIFIED
                    Step.PUBLISH, Step.REPLAY -> DurableSaveStage.PUBLISHED
                    Step.COMMIT -> DurableSaveStage.COMPLETE
                    else -> stage
                }
                val refused = when (action) {
                    Step.UNSUPPRESS -> Step.SUPPRESSION_PENDING
                    Step.UNMARK -> Step.MARKER_PENDING
                    else -> Step.INVALID
                }
                assertEquals(refused, action.next(stage.code, Step.FAILED))
                next = action.next(stage.code, if (changed && action == Step.PROVE) Step.REVISED else Step.OK)
            }
            assertEquals(Step.DONE, next)
        }
    }

    @Test fun noUnverifiedStageMayAdvanceTheRetirementChain() {
        for (stage in DurableSaveStage.entries) {
            if (stage == DurableSaveStage.COMPLETE) continue
            for (step in Step.entries.dropWhile { it != Step.COMMIT }) {
                for (signal in listOf(Step.OK, Step.FAILED, Step.REVISED)) {
                    assertEquals(Step.INVALID, step.next(stage.code, signal))
                }
            }
        }
        assertEquals(Step.INVALID, Step.WRITE.next(DurableSaveStage.QUEUED.code))
        assertEquals(Step.INVALID, Step.PUBLISH.next(DurableSaveStage.PUBLISHING.code))
        assertEquals(Step.INVALID, Step.REPLAY.next(DurableSaveStage.VERIFIED.code))
        assertEquals(Step.INVALID, Step.RETIRE.next(DurableSaveStage.COMPLETE.code, Step.REVISED))
    }

    @Test fun progressCountersRetainFloatRoundingWhileForcedMilestonesIgnoreThrottle() {
        val random = kotlin.random.Random(428)
        repeat(4096) {
            val total = random.nextInt(1, 1024)
            val count = random.nextInt(0, total + 1)
            val ratio = (count.toDouble() / total).toFloat()
            val values = floatArrayOf(.10f * count / total, .10f + .55f * ratio, .70f, .80f,
                .80f + .10f * count / total, .90f, .90f + .03f * ratio, .94f, .96f, .98f)
            for (step in Progress.entries) {
                fun result(now: Long) = CapturePolicy.saveProgress(step.ordinal, now, 100, count.toLong(), total.toDouble())
                val expected = values[step.ordinal]
                assertEquals(expected.toRawBits(), result(250).toRawBits())
                when (step) {
                    Progress.SOURCE, Progress.PCM, Progress.RECHECK, Progress.COPY -> assertEquals(-1f, result(249))
                    else -> assertEquals(expected.toRawBits(), result(249).toRawBits())
                }
            }
        }
    }
}
