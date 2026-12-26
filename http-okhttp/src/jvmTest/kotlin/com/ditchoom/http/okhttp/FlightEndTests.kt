package com.ditchoom.http.okhttp

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A flight that is cancelled answers all that wait for it, also when its coroutine never ran: cancelled before it was started, or before a
 * thread took it up. The orders are forced: nothing runs but what the test runs.
 */
class FlightEndTests {
    /** Keeps what it is given until [runAll]. */
    private class Held : CoroutineDispatcher() {
        private val waiting = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            waiting += block
        }

        fun runAll() {
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
    }

    private val rig = Rig { text("never asked") }
    private val lane = Held()
    private val flight =
        rig.url("/").let { url ->
            val request = asked(Request.Builder().url(url).build())
            Flight(CoroutineScope(SupervisorJob() + lane), rig.http, request, url.toHttpUrl(), { IOException("Canceled") }, BodyFailure())
        }

    @AfterTest
    fun end() = rig.close()

    /** Asks with the thread interrupted: one that would have to wait says so at once ("interrupted"), and does not hang the test. */
    private fun answersAtOnce(ask: () -> Unit) {
        Thread.currentThread().interrupt()
        try {
            assertEquals("Canceled", assertFailsWith<IOException> { ask() }.message)
        } finally {
            Thread.interrupted().let { }
        }
    }

    private fun allAreAnswered() {
        answersAtOnce { flight.awaitArrival().let { } }
        answersAtOnce { flight.awaitTrailers().let { } }
        answersAtOnce { flight.receive().let { } }
        assertEquals(emptyList(), rig.served.toList(), "nothing was sent")
    }

    @Test
    fun aFlightCancelledBeforeItWasStartedAnswersAllThatWait() {
        flight.cancel()
        flight.start().let { }
        lane.runAll()
        allAreAnswered()
    }

    @Test
    fun aFlightCancelledBeforeAThreadTookItUpAnswersAllThatWait() {
        flight.start().let { }
        flight.cancel()
        lane.runAll()
        allAreAnswered()
    }
}
