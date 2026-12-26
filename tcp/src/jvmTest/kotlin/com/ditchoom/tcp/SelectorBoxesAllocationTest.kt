package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertSame

/**
 * The exact gates of this module ([com.ditchoom.testshared.AllocationWindows.assertLoopBytes]) make no allowance for the box the JDK's selector makes
 * of a descriptor past `Integer`'s cache, because their tasks widen that cache past every descriptor. This is the task's side of that, on
 * each host: with the cache too small a gate would measure how many descriptors its JVM holds.
 */
class SelectorBoxesAllocationTest {
    @Test
    fun theIntegerCacheCoversEveryDescriptorOfThisSystem() {
        // Boxed twice each: the same object only where the cache holds it. A Windows handle is four times its place in the handle table.
        val highest = if (System.getProperty("os.name").startsWith("Windows")) 1_048_576 else 65_536
        val once: Any = highest
        val again: Any = highest
        assertSame(once, again, "$highest is boxed anew: this gate task runs without -XX:AutoBoxCacheMax (root build.gradle.kts)")
    }
}
