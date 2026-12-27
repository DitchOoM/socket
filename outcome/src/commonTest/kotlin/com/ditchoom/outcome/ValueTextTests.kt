package com.ditchoom.outcome

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * `@Value` replaces `data class` on public types: a field can be added later without breaking a compiled caller. A trace, a replay golden
 * or a failure message may read the text of one, so the generated `toString` must be the form a data class wrote: the simple name, then
 * `name=value` for every constructor property in order.
 */
class ValueTextTests {
    @Value
    class Pair(
        val first: Int,
        val second: String?,
    )

    class Holder {
        @Value
        class Nested(
            val at: Long,
            val inner: Pair,
        )
    }

    @Value
    class Generic<T>(
        val value: T,
        val count: Int,
    )

    data class DataPair(
        val first: Int,
        val second: String?,
    )

    @Test
    fun theTextOfAValueClassIsTheTextOfADataClass() {
        assertEquals(DataPair(1, "x").toString().replace("DataPair", "Pair"), Pair(1, "x").toString())
        assertEquals("Pair(first=1, second=null)", Pair(1, null).toString())
    }

    @Test
    fun aNestedClassIsNamedBySimpleName() {
        assertEquals("Nested(at=5, inner=Pair(first=1, second=x))", Holder.Nested(5, Pair(1, "x")).toString())
    }

    @Test
    fun aGenericClassPrintsItsValue() {
        assertEquals("Generic(value=abc, count=2)", Generic("abc", 2).toString())
    }

    @Test
    fun equalityAndHashCodeCoverEveryField() {
        assertEquals(Pair(1, "x"), Pair(1, "x"))
        assertEquals(Pair(1, "x").hashCode(), Pair(1, "x").hashCode())
        assertNotEquals(Pair(1, "x"), Pair(1, "y"))
        assertNotEquals(Pair(1, "x"), Pair(2, "x"))
        assertNotEquals<Any>(Pair(1, "x"), DataPair(1, "x"))
    }
}
