package com.ditchoom.api.ksp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The public results of the lookups compare by what they hold, print what they hold, and have no `copy` and no `componentN` (owner decision O1). */
class ResultEqualityTest {
    private fun hasCopyOrComponent(type: Class<*>): Boolean = type.methods.any { it.name == "copy" || it.name.startsWith("component") }

    @Test
    fun resultsWithTheSameFieldsAreEqual() {
        assertEquals(PartLookup.Refused("no"), PartLookup.Refused("no"))
        assertNotEquals(PartLookup.Refused("no"), PartLookup.Refused("yes"))
        assertEquals(LoopRef.Shared("readEach"), LoopRef.Shared("readEach"))
        assertNotEquals<LoopRef>(LoopRef.Shared("a"), LoopRef.Shared("b"))
        assertEquals(PartLookup.Refused("no").hashCode(), PartLookup.Refused("no").hashCode())
    }

    @Test
    fun aResultWithoutFieldsIsOneObjectThatPrintsItsName() {
        assertSame(CodecLookupResult.Missing, CodecLookupResult.Missing)
        assertEquals("Missing", CodecLookupResult.Missing.toString())
        assertEquals("Missing", RequestCodecsLookup.Missing.toString())
    }

    @Test
    fun aResultPrintsWhatItHolds() {
        assertTrue(PartLookup.Refused("the reason").toString().contains("the reason"))
        assertTrue(LoopRef.Shared("readEach").toString().contains("readEach"))
    }

    @Test
    fun noResultHasCopyOrComponentN() {
        val types =
            listOf(
                CodecRef.Named::class.java,
                CodecRef.Generated::class.java,
                CodecRef.BuiltIn::class.java,
                CodecLookupResult.Found::class.java,
                RequestCodecsLookup.Found::class.java,
                LoopRef.Shared::class.java,
                LoopRef.Own::class.java,
                PartRule.Decimal::class.java,
                PartRule.Text::class.java,
                PartRule.EnumName::class.java,
                PartRule.Levels::class.java,
                PartRule.Display::class.java,
                PartLookup.Found::class.java,
                PartLookup.Refused::class.java,
            )
        for (type in types) assertFalse(hasCopyOrComponent(type), "${type.simpleName} has copy or componentN")
    }
}
