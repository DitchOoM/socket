package com.ditchoom.websocket

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Wait
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A server that refuses the upgrade and says when to ask again (`Retry-After`) is asked again then, and not at the plan's first wait. */
class WsRetryAfterTest {
    private class Keeping : MachineFactory {
        val ends = ArrayList<Failure>()

        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = Recorder()

        override fun verdict(end: Failure): Failure = end.also { ends += it }
    }

    /** A session on the default plan whose first upgrade was answered with [head]. */
    private class Refused(
        head: String,
    ) {
        private val made = Keeping()
        val transport = VirtualTransport(VirtualClock())

        init {
            val session = Session(made, Limits.Default, Reconnect.Default)
            // On the test's own thread: the session goes on inside the calls below.
            suspend { session.runOn(WebSocket.over(transport, WsRequest("example.com", "/"))) }
                .startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })
            transport.open().feed("HTTP/1.1 $head\r\nContent-Length: 0\r\n\r\n")
            transport.link.room(1 shl 16)
        }

        val wait: Wait get() = assertIs<FailureKind.Busy>(made.ends.first().kind).wait

        fun dialsAfter(time: Duration): Int {
            transport.advance(time.inWholeNanoseconds)
            return transport.dials
        }
    }

    @Test
    fun aBusyServerThatSaysWhenIsDialedAgainThen() {
        val refused = Refused("503 Service Unavailable\r\nRetry-After: 30")
        assertEquals(Wait.AtLeast(30.seconds), refused.wait)
        assertEquals(1, refused.dialsAfter(30.seconds), "dialed before the time the server said")
        assertEquals(2, refused.dialsAfter(250.milliseconds), "not dialed when the time was over")
    }

    @Test
    fun aBusyServerThatSaysNothingIsDialedAgainAtTheFirstWait() {
        val refused = Refused("503 Service Unavailable")
        assertEquals(Wait.Unstated, refused.wait)
        assertEquals(2, refused.dialsAfter(250.milliseconds))
    }

    @Test
    fun aRateLimitIsHeardToo() = assertEquals(Wait.AtLeast(7.seconds), Refused("429 Too Many Requests\r\nretry-after: 7").wait)

    /** HTTP reads seconds only, and so does this. */
    @Test
    fun aDateIsNotHeard() = assertEquals(Wait.Unstated, Refused("503 Busy\r\nRetry-After: Wed, 21 Oct 2026 07:28:00 GMT").wait)

    /** The plan waits ten minutes of it at most. */
    @Test
    fun aDayIsNotWaitedFor() {
        val refused = Refused("503 Service Unavailable\r\nRetry-After: 86400")
        assertEquals(1, refused.dialsAfter(10.minutes))
        assertEquals(2, refused.dialsAfter(250.milliseconds))
    }
}
