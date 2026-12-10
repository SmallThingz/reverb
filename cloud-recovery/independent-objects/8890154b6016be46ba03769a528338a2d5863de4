package app.smallthingz.reverb

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import app.smallthingz.nativecomponents.reverb.EntryPolicy
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import java.io.Serializable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ReverbEntryContractTest {
    @Test fun producerTargetsTheSameExplicitEndpointIncludingApplicationIdSuffix() {
        val app: Application = RuntimeEnvironment.getApplication()
        for (context in listOf(app, object : ContextWrapper(app) {
            override fun getPackageName() = "fixture.suffixed"
        })) {
            val original = Intent(context, MainActivity::class.java)
            val intent = EntryPolicy.launchIntent(context)
            assertEquals(original.component, intent.component)
            assertTrue(original.filterEquals(intent))
            assertEquals(0, intent.flags)
            assertNull(intent.extras)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("caller", true)
            assertEquals(0, EntryPolicy.launchIntent(context).flags)
            assertNull(EntryPolicy.launchIntent(context).extras)
        }
    }

    @Test fun orientationUsesTheOriginalSmallestWidthBoundary() {
        for (dp in listOf(Int.MIN_VALUE, 0, 599, 600, 601, Int.MAX_VALUE))
            assertEquals(if (dp < 600) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, EntryPolicy.orientation(dp))
    }

    /** Android passes the unmarshalled List to JNI, not a second managed copy. */
    private class CountedRoutes : ArrayList<Any?>() {
        var iterations = 0
        override fun iterator(): MutableIterator<Any?> {
            iterations++
            return super.iterator()
        }
    }

    @Test fun restoreTraversesOnceAndRejectsTheWholeMalformedTail() {
        val input = CountedRoutes().apply {
            add("home")
            repeat(150) { add(if (it % 2 == 0) "about" else "library") }
        }
        val saved = Bundle().apply { putSerializable(NATIVE_ROUTES, input) }
        val expected = List(input.size) { input[it] }
        assertEquals(expected, EntryPolicy.restoreRoutes(false, saved, null).snapshot())
        assertEquals(1, input.iterations)
        for (bad in listOf(null, 10)) {
            input.add(bad)
            input.iterations = 0
            val stack = EntryPolicy.restoreRoutes(false, saved, null)
            assertEquals(listOf("home"), stack.snapshot())
            assertEquals(1, input.iterations)
            assertFalse(stack.back())
            assertTrue(stack.navigate("library"))
            assertEquals(listOf("home", "library"), stack.snapshot())
            input.removeAt(input.lastIndex)
        }
    }

    @Test fun explicitNullAndMalformedModernStateNeverReviveLegacyDestination() {
        val legacy = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "library")) }
        for (bad in listOf(null, 4, arrayListOf("home", "about", null), arrayListOf("home", 2))) {
            val saved = Bundle().apply { putSerializable(NATIVE_ROUTES, bad) }
            assertEquals(listOf("home"), EntryPolicy.restoreRoutes(false, saved, legacy).snapshot())
        }
        assertEquals(listOf("home", "library"), EntryPolicy.restoreRoutes(false, Bundle(), legacy).snapshot())
        assertEquals(listOf("onboarding"), EntryPolicy.restoreRoutes(true, Bundle(), legacy).snapshot())
    }

    // Virtual wire list: no backing array proportional to its untrusted size.
    private class Wire(
        val reported: Int,
        val actual: Int = reported,
        val before: (String, Int) -> Unit = { _, _ -> },
        val item: (Int) -> Any? = { routeAt(it) }
    ) : AbstractList<Any?>(), Serializable {
        var iterations = 0
        override val size: Int get() {
            before("size", 0)
            return reported
        }
        override fun get(index: Int): Any? = throw AssertionError("indexed restore")
        override fun iterator(): Iterator<Any?> {
            iterations++
            before("iterator", 0)
            return object : Iterator<Any?> {
                var index = 0
                override fun hasNext(): Boolean {
                    before("hasNext", index)
                    return index < actual
                }
                override fun next(): Any? {
                    before("next", index)
                    if (index >= actual) throw NoSuchElementException()
                    return item(index++)
                }
            }
        }
    }

    private companion object {
        fun routeAt(i: Int) = when {
            i == 0 -> "home"
            i % 2 == 1 -> "about"
            else -> "settings"
        }
    }

    private fun restore(wire: Serializable): NativeRouteStack {
        val saved = Bundle().apply { putSerializable(NATIVE_ROUTES, wire) }
        val legacy = Bundle().apply {
            putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "library"))
        }
        return EntryPolicy.restoreRoutes(false, saved, legacy)
    }

    private fun entries(stack: NativeRouteStack) =
        NativeRouteStack::class.java.getDeclaredField("entries").run {
            isAccessible = true
            get(stack) as ByteArray
        }

    private fun assertNeutral(stack: NativeRouteStack) {
        assertEquals("home", stack.current)
        assertEquals(listOf("home"), stack.snapshot())
        assertFalse(stack.back())
    }

    @Test fun nullIteratorDoesNotReviveLegacy() {
        // Java proxy can return a genuine JVM null, not a Kotlin null-cast exception.
        val wire = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(List::class.java)) { _, method, _ ->
            when (method.name) {
                "size" -> 2
                "iterator" -> null
                else -> throw AssertionError(method.name)
            }
        }
        assertNeutral(restore(wire as Serializable))
    }

    @Test fun sizeMustMatchStreamInBothDirections() {
        for ((reported, actual) in listOf(4 to 3, 4 to 5, 0 to 1, 1 to Int.MAX_VALUE)) {
            var reads = 0
            val wire = Wire(reported, actual, before = { op, _ ->
                if (op == "next") assertTrue("read past declared size", ++reads <= reported)
            })
            assertNeutral(restore(wire))
            assertEquals(1, wire.iterations)
        }
    }

    @Test fun runtimeFailuresAtEachReadBoundaryDiscardModernStream() {
        for (site in listOf("size", "iterator", "next", "hasNext")) {
            var hit = false
            val wire = Wire(5, before = { op, index ->
                if (op == site && index == (if (site == "size" || site == "iterator") 0 else 3)) {
                    hit = true
                    throw IllegalStateException(site)
                }
            })
            assertNeutral(restore(wire))
            assertTrue(site, hit)
        }
    }

    @Test fun streamErrorEscapesUnchanged() {
        val error = AssertionError("fatal stream failure")
        val wire = Wire(6, before = { op, i -> if (op == "next" && i == 4) throw error })
        try {
            restore(wire)
            fail("restore swallowed Error")
        } catch (caught: AssertionError) {
            assertSame(error, caught)
        }
    }

    @Test fun intMaxRepeatIsRejectedBeforeIteratorCreation() {
        for (n in listOf(-1, 262145, Int.MAX_VALUE)) {
            val wire = Wire(n, before = { op, _ ->
                if (op == "iterator") throw AssertionError("opened invalid/oversized stream")
            }) { "home" }
            assertNeutral(restore(wire))
            assertEquals(0, wire.iterations)
        }
    }

    @Test fun validDeepStreamsSurviveThroughExactSavedWireLimit() {
        for (n in listOf(100001, 262144)) {
            val wire = Wire(n)
            val stack = restore(wire)
            val snapshot = stack.snapshot()
            assertEquals(n, snapshot.size)
            assertEquals(routeAt(n - 1), stack.current)
            for (i in snapshot.indices) assertEquals(routeAt(i), snapshot[i])
            assertEquals(1, wire.iterations)
        }
    }

    @Test fun duplicateHeavyStreamAllocatesForAcceptedIdsOnly() {
        val wire = Wire(4096) { if (it == 0) "home" else "about" }
        val stack = restore(wire)
        assertEquals(listOf("home", "about"), stack.snapshot())
        assertEquals(entries(restore(Wire(2))).size, entries(stack).size)
        assertTrue(entries(stack).size <= 8)
    }

    @Test fun lateMalformedItemDiscardsGrownStorageAndStaleTail() {
        val stack = restore(Wire(4097) { if (it == 4096) null else routeAt(it) })
        assertNeutral(stack)
        val clean = entries(restore(Wire(1)))
        assertArrayEquals(clean, entries(stack))
        assertTrue(stack.navigate("settings"))
        assertEquals(listOf("home", "settings"), stack.snapshot())
    }
}
