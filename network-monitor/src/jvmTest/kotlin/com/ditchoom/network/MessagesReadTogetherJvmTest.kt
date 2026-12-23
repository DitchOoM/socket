package com.ditchoom.network

import kotlin.test.Test
import kotlin.test.assertEquals

/** How many queued routing messages one look at the network answers, on the JVM's reader. The first was read before. */
class MessagesReadTogetherJvmTest {
    /** Receives that [answers] let through, when the socket says that a message is queued for as many as it has answers. */
    private fun readsOf(vararg answers: Long): Int {
        var reads = 0
        readWhatWaits(queued = { reads < answers.size }, receive = { answers[reads++] })
        return reads
    }

    @Test
    fun everythingThatWaitsIsReadBeforeTheLook() = assertEquals(3, readsOf(48, 1024, 48))

    @Test
    fun nothingQueuedReadsNothingMore() = assertEquals(0, readsOf())

    @Test
    fun aClosedSocketEndsTheReading() = assertEquals(1, readsOf(0, 48))

    @Test
    fun anErrorEndsTheReadingAndTheNextWaitMeetsItAgain() = assertEquals(2, readsOf(48, -1, 48))

    @Test
    fun aStormWithoutAPauseIsAnsweredWhileItLasts() {
        var reads = 0
        readWhatWaits(queued = { true }, receive = { 48L.also { reads++ } })
        assertEquals(MESSAGES_AT_ONCE - 1, reads)
    }

    @Test
    fun aMessageThatIsNotQueuedIsNotWaitedFor() {
        var received = 0
        readWhatWaits(queued = { false }, receive = { 48L.also { received++ } })
        assertEquals(0, received, "a blocking read would have waited for the next message")
    }
}
