package app.smallthingz.reverb

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The released storage adapters have an API only in the reliability source set. */
@RunWith(RobolectricTestRunner::class)
class RangeUiStateNotificationsTest {
    @Test fun releasedNullPathReturnsExactStorageObjects() {
        val generic = mutableStateOf("original")
        val floating = mutableFloatStateOf(1f)
        val integer = mutableIntStateOf(1)
        assertSame(generic, legacyRangeUiState(generic, null))
        assertSame(floating, legacyRangeUiState(floating, null))
        assertSame(integer, legacyRangeUiState(integer, null))
    }

    @Test fun notificationReadsAlreadyCommittedStorageAndPreservesIdentity() {
        val first = String(charArrayOf('a'))
        val second = String(charArrayOf('a'))
        // A custom delegate deliberately replaces equal values. The notification wrapper must
        // preserve that delegate's behavior, without imposing the default cell's equality rule.
        val storage = object : MutableState<String> {
            override var value = first
            override fun component1() = value
            override fun component2(): (String) -> Unit = { value = it }
        }
        var observed: String? = null
        val wrapper = legacyRangeUiState(storage) { observed = storage.value }
        wrapper.value = second
        assertSame(second, storage.value)
        assertSame(second, observed)
        wrapper.component2()(first)
        assertSame(first, observed)
    }

    @Test fun primitiveAccessAndBoxedOrDestructuredWritesNotifyWithoutChangingValues() {
        val floatStorage = mutableFloatStateOf(1f)
        val intStorage = mutableIntStateOf(1)
        var floats = 0
        var ints = 0
        val floating = legacyRangeUiState(floatStorage) { floats++ }
        val integer = legacyRangeUiState(intStorage) { ints++ }
        floating.floatValue = Float.NaN
        assertTrue(floatStorage.floatValue.isNaN())
        floating.value = 7f
        floating.component2()(-0f)
        integer.intValue = Int.MAX_VALUE
        integer.value = Int.MIN_VALUE
        integer.component2()(9)
        assertEquals((-0f).toBits(), floatStorage.floatValue.toBits())
        assertEquals(floatStorage.floatValue.toBits(), floating.floatValue.toBits())
        assertEquals(9, integer.intValue)
        assertEquals(3, floats)
        assertEquals(3, ints)
    }
}
