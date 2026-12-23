package com.ditchoom.quic.quiche.core.testing

import kotlin.test.Test
import kotlin.test.assertSame

/**
 * No allocation gate of this module takes the JDK selector's boxes off its reading: the task's `Integer` cache covers every descriptor, so
 * there are none. This is the task's side of that: with the cache too small a gate would measure how many descriptors its JVM holds.
 */
class SelectorBoxesAllocationTests {
    @Test
    fun theIntegerCacheCoversEveryDescriptorOfThisSystem() {
        // Boxed twice each: the same object only where the cache holds it. A Windows handle is four times its place in the handle table.
        val highest = if (System.getProperty("os.name").startsWith("Windows")) 1_048_576 else 65_536
        val once: Any = highest
        val again: Any = highest
        assertSame(once, again, "$highest is boxed anew: this gate task runs without -XX:AutoBoxCacheMax (root build.gradle.kts)")
    }
}
