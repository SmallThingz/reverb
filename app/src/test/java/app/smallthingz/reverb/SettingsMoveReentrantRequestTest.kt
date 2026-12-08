package app.smallthingz.reverb

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsMoveReentrantRequestTest {
    @Test fun synchronousResetOfARequestsBWithoutOverwritingItsPendingScan() = runBlocking {
        val calls = mutableListOf<String>()
        val admitted = mutableListOf<String>()
        val published = mutableListOf<Boolean>()
        val holding = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        lateinit var owner: SettingsMoveAvailabilityOwner
        coroutineScope {
            var requestB = false
            owner = SettingsMoveAvailabilityOwner(
                scope = this,
                scan = { target, mayStart ->
                    calls += target
                    if (!mayStart()) false else {
                        admitted += target
                        if (target == "H") {
                            holding.complete(Unit)
                            release.await()
                        }
                        true
                    }
                },
                publish = { available ->
                    published += available
                    if (!available && requestB) {
                        requestB = false
                        owner.request("B", 0)
                    }
                },
            )
            owner.request("H", 0)
            holding.await()
            try {
                requestB = true
                owner.request("A", 0)
                assertEquals(listOf(false, false, false), published)
                assertEquals(listOf("H"), calls)
            } finally {
                release.complete(Unit)
            }
        } // Join the real queue worker, not an event that an incorrect owner might never emit.
        assertEquals(listOf("H", "B"), calls)
        assertEquals(listOf("H", "B"), admitted)
        assertEquals(listOf(false, false, false, true), published)
        owner.close()
    }
}
