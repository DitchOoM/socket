@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import kotlin.test.Test
import kotlin.test.assertSame

/** What a pass answers with says only a count, so the links of a process answer with the same objects and hold none of their own. */
class PassResultsTests {
    private val one = PassResults()
    private val other = PassResults()

    @Test
    fun twoLinksAnswerAReceiveWithTheSameObjects() {
        one.receiving(ROOM)
        other.receiving(ROOM)
        for (count in 0..ROOM) {
            assertSame(one.got(count), other.got(count))
            assertSame(one.backlog(count), other.backlog(count))
        }
    }

    @Test
    fun twoLinksAnswerASendWithTheSameObjects() {
        one.sending(ROOM)
        other.sending(ROOM)
        for (count in 0..ROOM) assertSame(one.took(count), other.took(count))
    }

    private companion object {
        const val ROOM = 64
    }
}
