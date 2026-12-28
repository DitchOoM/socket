package com.ditchoom.tcp

import com.ditchoom.io.chunk.InlineRun
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Accepted connections that wait in a channel, handed on from one thread: how many go before somebody else on it has a turn. */
class HandOnEachTests {
    @Test
    fun aFullChannelLetsOthersHaveATurn() =
        runTest {
            val queued = Channel<Int>(Channel.UNLIMITED)
            repeat(QUEUED) { queued.trySend(it) }
            queued.close()
            var handedOn = 0
            var atTheirTurn = 0
            queued.handOnEach { if (++handedOn == 1) launch { atTheirTurn = handedOn } }
            assertEquals(QUEUED, handedOn)
            assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$atTheirTurn were handed on before anybody else had a turn")
        }

    private companion object {
        const val QUEUED = 1_000
    }
}
