package com.ditchoom.io

import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The shared allocation gate's own proof: a charge that lands in one window (a JIT compile request's) is not held against the code, and
 * an allocation the code makes every time it runs is.
 */
class AllocationWindowsTest {
    @Volatile
    private var sink: Any? = null

    @Test
    fun aChargeInOneWindowIsNotTheCodes() {
        var window = 0
        val smallest =
            AllocationWindows.smallestOf {
                if (window++ == 3) sink = ByteArray(4096)
            }
        assertEquals(0L, smallest, "one window of eight allocated; the code allocates nothing")
    }

    @Test
    fun anAllocationInEveryWindowIsCaught() {
        val smallest = AllocationWindows.smallestOf { sink = ByteArray(1024) }
        assertTrue(smallest >= 1024, "the planted array is in every window: $smallest")
    }

    @Test
    fun aWindowThatHeldPassesAndAllWindowsOverFail() {
        AllocationWindows.holdsInSmallestOf { window -> if (window < 7) throw AssertionError("allocated in window $window") }
        assertFailsWith<AssertionError> {
            AllocationWindows.holdsInSmallestOf { window -> throw AssertionError("allocated in window $window") }
        }
    }
}
