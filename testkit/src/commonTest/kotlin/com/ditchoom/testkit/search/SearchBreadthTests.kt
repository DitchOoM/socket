package com.ditchoom.testkit.search

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SearchBreadthTests {
    private val breadth = SearchBreadth.of(onDesktop = 24, onSlowHost = 3)

    @Test
    fun eachHostGetsItsOwnCount() {
        assertEquals(24, breadth.on(SearchHost.Desktop))
        assertEquals(3, breadth.on(SearchHost.Emulator))
    }

    @Test
    fun theCountOfThisRunIsOneOfTheTwo() {
        assertEquals(breadth.on(searchHostOfThisRun()), breadth.count)
    }

    @Test
    fun theEmulatorsSeedsAreTheFirstOfTheDesktops() {
        assertEquals((1L..3L).toList(), (1L..breadth.on(SearchHost.Emulator).toLong()).toList())
        assertEquals(1L..breadth.count.toLong(), breadth.seeds)
    }

    @Test
    fun casesAreTheFirstOfTheListInItsOrder() {
        val all = listOf("a", "b", "c", "d")
        val some = SearchBreadth.of(onDesktop = 4, onSlowHost = 2)
        assertEquals(all.take(some.count), some.of(all))
        assertEquals(listOf("a", "b"), all.take(some.on(SearchHost.Emulator)))
    }

    @Test
    fun aListShorterThanTheDesktopsCountIsRefused() {
        val breadth = SearchBreadth.of(onDesktop = 5, onSlowHost = 1)
        assertFailsWith<SearchBreadthRefused.FewerCasesThanTheDesktopRuns> { breadth.of(listOf(1, 2)) }
    }

    @Test
    fun anEmulatorWithNoneOrMoreThanTheDesktopIsRefused() {
        assertFailsWith<SearchBreadthRefused.SlowHostOutsideDesktop> { SearchBreadth.of(onDesktop = 5, onSlowHost = 0) }
        assertFailsWith<SearchBreadthRefused.SlowHostOutsideDesktop> { SearchBreadth.of(onDesktop = 5, onSlowHost = 6) }
    }
}
