package com.ditchoom.http.client

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.Renewal
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(InternalIoApi::class)
class LendingsTest {
    @Test
    fun numbersDoNotBeginAgain() {
        val lendings = Lendings(first = -2)
        assertEquals(false, lendings.areSpent)
        assertEquals(true, lendings.enter(-2))
        assertEquals(Renewal.InUse, lendings.over())
        assertEquals(true, lendings.areSpent, "the exchange is given up before a number comes again")
        assertEquals(false, lendings.enter(-2))
        lendings.exit(-2)
        assertEquals(true, lendings.enter(-1), "an exit that came late took nobody out")
        lendings.exit(-1)
        assertEquals(Renewal.Renewed, lendings.over())
    }
}
