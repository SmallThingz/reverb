package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureLifetime.Startup
import app.smallthingz.reverb.CaptureLifetime.StartupEffect
import app.smallthingz.reverb.CaptureLifetime.StartupEffect.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class CaptureStartupOrderTest {
    private fun trace(phase: Startup, expected: List<StartupEffect>,
        answer: (StartupEffect, Int) -> Boolean = { _, _ -> true }, verdict: Boolean = true) {
        for (cut in -1..expected.lastIndex) {
            val seen = mutableListOf<StartupEffect>()
            val failure = IOException("startup boundary $cut")
            fun run() = CaptureLifetime.startup(phase) { number ->
                val effect = StartupEffect.entries[number]
                val at = seen.size
                seen += effect
                assertEquals(expected[at], effect)
                if (cut == at) throw failure
                answer(effect, at)
            }
            if (cut < 0) assertEquals(verdict, run())
            else assertSame(failure, assertThrows(IOException::class.java) { run() })
            assertEquals(expected.take(if (cut < 0) expected.size else cut + 1), seen)
        }
    }

    @Test fun bootstrapKeepsOwnerAndRecoveryOrderingIncludingIntentFailure() {
        val initialized = listOf(STORES, CHANNEL, BOOT_NOTICE, AUDIO_OWNER, EXPORT_EXECUTOR, SAVE_EXECUTOR,
            SAVE_RECOVERY, DURABILITY_EXECUTOR, CLEAR_EXECUTOR, READ_INTENT)
        trace(Startup.BOOTSTRAP, initialized + QUEUE_PREPARATION)
        trace(Startup.BOOTSTRAP, initialized + listOf(INTENT_FAILED, QUEUE_PREPARATION),
            answer = { effect, _ -> effect != READ_INTENT })
        trace(Startup.BOOTSTRAP, initialized + QUEUE_PREPARATION,
            answer = { effect, _ -> effect != QUEUE_PREPARATION }, verdict = false)
    }

    @Test fun readinessNeedsBothDirectoryOwnersAndAllOrderedConfigurationEffects() {
        trace(Startup.PREPARE, listOf(WAIT_DIRECTORIES, CURRENT, ADMIT_STORES, LOAD_PREFERENCES,
            CONFIGURE, RESOLVE_TARGET, SYNC_TILE, PUBLISH_READY))
        trace(Startup.PREPARE, listOf(WAIT_DIRECTORIES, CURRENT),
            answer = { effect, _ -> effect != CURRENT }, verdict = false)
        trace(Startup.PREPARE_FAILED, listOf(CLEAR_PENDING, CURRENT, PAUSE_FAILURE))
        trace(Startup.PREPARE_FAILED, listOf(CLEAR_PENDING, CURRENT),
            answer = { effect, _ -> effect != CURRENT }, verdict = false)
    }

    @Test fun startupDeploymentReadsGenerationAfterReadinessAndSelectsOneEffect() {
        val sampled = listOf(CURRENT, SAMPLE_INTENT, MAY_AUTO_START, SAMPLE_GENERATION, SHOULD_REQUEUE)
        trace(Startup.ADOPT, sampled + REQUEUE)
        trace(Startup.ADOPT, sampled + START, answer = { effect, _ -> effect != SHOULD_REQUEUE })
        trace(Startup.ADOPT, listOf(CURRENT, SAMPLE_INTENT, MAY_AUTO_START),
            answer = { effect, _ -> effect != MAY_AUTO_START }, verdict = false)
        trace(Startup.CLAIM_ADOPTION, listOf(CURRENT, OWN_ADOPTION))
        trace(Startup.CLAIM_ADOPTION, listOf(CURRENT),
            answer = { _, _ -> false }, verdict = false)
        trace(Startup.ADOPT, listOf(CURRENT), answer = { _, _ -> false }, verdict = false)
        trace(Startup.ADOPT, sampled + REQUEUE, answer = { effect, _ -> effect != REQUEUE }, verdict = false)
    }

    @Test fun retirementClaimSeparatesTheTwoDestructionObservations() {
        for (beforeClaim in listOf(false, true)) {
            var current = beforeClaim
            var pending = true
            val seen = mutableListOf<StartupEffect>()
            val accepted = CaptureLifetime.startup(Startup.CLAIM_ADOPTION) { code ->
                val effect = StartupEffect.entries[code]
                seen += effect
                when (effect) {
                    CURRENT -> current
                    OWN_ADOPTION -> {
                        current = false // The Service retires after adoption's claim.
                        try {
                            assertFalse(CaptureLifetime.startup(Startup.ADOPT) { next ->
                                val inner = StartupEffect.entries[next]
                                seen += inner
                                assertEquals(CURRENT, inner)
                                current
                            })
                        } finally {
                            pending = false
                        }
                        true
                    }
                    else -> error("unexpected startup step ${effect.name}")
                }
            }
            assertEquals(beforeClaim, accepted)
            assertEquals(!beforeClaim, pending)
            assertEquals(if (beforeClaim) listOf(CURRENT, OWN_ADOPTION, CURRENT) else listOf(CURRENT), seen)
        }
    }

    @Test fun packedStartupChoicesKeepTheOriginalAutomaticAndStickyTruthTable() {
        for (bits in 0..31) {
            val intended = bits and 1 != 0
            val blocked = bits and 2 != 0
            val persistenceFailed = bits and 4 != 0
            val destroying = bits and 8 != 0
            val listening = bits and 16 != 0
            val auto = intended && !blocked && !persistenceFailed && !destroying
            val state = if (listening) ReverbService.STATE_LISTENING else ReverbService.STATE_PAUSED
            assertEquals(auto, CaptureLifetime.startupAllowsAutomaticListening(intended, destroying, blocked, persistenceFailed))
            assertEquals(auto && listening, CaptureLifetime.startupShouldRequeue(intended, state, destroying, blocked, persistenceFailed))
        }
    }
}
