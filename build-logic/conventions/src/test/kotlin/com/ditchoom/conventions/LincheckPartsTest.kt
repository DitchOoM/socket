package com.ditchoom.conventions

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LincheckPartsTest {
    private val seconds = mapOf("A" to 860, "B" to 420, "C" to 350, "D" to 140)

    @Test
    fun everyClassIsInOnePartInWhateverOrderTheyCome() {
        val classes = listOf("A", "B", "C", "D", "New", "Other")
        val dealt = dealLincheck(classes, seconds, 2)
        assertEquals(classes.sorted(), dealt.flatten().sorted())
        assertEquals(dealt, dealLincheck(classes.reversed(), seconds, 2))
    }

    @Test
    fun thePartsTakeAboutEquallyLong() {
        val dealt = dealLincheck(seconds.keys, seconds, 2)
        val each = dealt.map { part -> part.sumOf { seconds.getValue(it) } }
        assertTrue(each.max() - each.min() <= 100, "$each")
    }

    @Test
    fun aFileOfAModuleIsReadForItAlone() {
        val lines = listOf("# text", "", "tcp A 9", "io A 4", "tcp B 1")
        assertEquals(mapOf("A" to 9, "B" to 1), secondsOf("tcp", lines))
        assertEquals("A", outerClass("A\$inner\$1.class"))
    }
}
