package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readString
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.call.Attempt
import com.ditchoom.sansio.call.CallInfo
import com.ditchoom.sansio.call.CallResult
import com.ditchoom.sansio.call.Interceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * An attempt that is over reaches no later one, when the lane is still inside it as the call goes on: an interceptor
 * that gives up on an attempt and runs the next (a timeout per attempt) starts it while the first connection's lane is
 * stopped mid-event, and the lane then goes on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LateEventTest {
    /** Runs the attempt until the test cancels [first], and once more when it did. */
    private class RunsAgain : Interceptor {
        val first = Job()

        override suspend fun <R> intercept(
            call: CallInfo,
            attempt: Attempt<R>,
        ): CallResult<R> =
            try {
                withContext(first) { attempt.run() }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                attempt.run()
            }
    }

    /** How a call takes its response, and the text it took. */
    private enum class Takes {
        Whole {
            override suspend fun from(
                ex: Exchange,
                got: StringBuilder,
            ): Outcome<Unit> =
                ex.read(Bodies.Text).fold({
                    got.append(it)
                    Outcome.Ok
                }, { Outcome.failed(it) })
        },
        OnCaller {
            override suspend fun from(
                ex: Exchange,
                got: StringBuilder,
            ): Outcome<Unit> = ex.readEach { got.append(it.text()) }
        },
        OnLane {
            override suspend fun from(
                ex: Exchange,
                got: StringBuilder,
            ): Outcome<Unit> = ex.readEach(PieceDelivery.ConnectionThread { got.append(it.text()) })
        }, ;

        abstract suspend fun from(
            ex: Exchange,
            got: StringBuilder,
        ): Outcome<Unit>
    }

    /** The first attempt's lane stops at [point], the second attempt gets half its response, and the first lane goes on. */
    private fun TestScope.theSecondAttemptIsAnsweredWhole(
        point: Int,
        takes: Takes,
    ) {
        val where = "$takes, stopped at $point"
        var stop: () -> Unit = {}
        val o =
            Origin(pause = { at ->
                if (at == point) stop()
            })
        val again = RunsAgain()
        val got = StringBuilder()
        val call =
            async {
                val ex = o.http.intercept(again).begin(Origin.GET)
                ex.path("/")
                takes.from(ex, got)
            }
        runCurrent()
        val first = o.open()
        val links = arrayListOf(first)
        stop = {
            stop = {}
            again.first.cancel()
            runCurrent()
            if (o.net.waiting > 0) {
                val second = o.open()
                links.add(second)
                second.feed("HTTP/1.1 200 OK\r\ncontent-length: 6\r\n\r\nabc")
                runCurrent()
            }
        }
        first.feed(Origin.ok("one"))
        runCurrent()
        assertEquals(2, links.size, "$where: the second attempt went out on a connection of its own")
        if (call.isCompleted) fail("$where: answered ${call.getCompleted()} with \"$got\", half of its content")
        links[1].feed("def")
        runCurrent()
        assertTrue(call.isCompleted, "$where: the whole response answers")
        call.getCompleted().value()
        // A piece of the first attempt reaches a streaming handler only when it did so before the interceptor gave up on it.
        assertEquals("abcdef", got.removePrefix("one").toString(), where)
        if (takes == Takes.Whole) assertEquals("abcdef", got.toString(), where)
        for (link in links) assertEquals(0, link.keptOutstanding, "$where: every piece released")
        assertEquals(0, o.pool.lentCount(), where)
    }

    @Test
    fun theEndOfAnAttemptGivenUpOnNeverAnswersTheNextOne() =
        runTest { for (takes in Takes.entries) theSecondAttemptIsAnsweredWhole(Pool.BEFORE_SETTLE, takes) }

    @Test
    fun aPieceOfAnAttemptGivenUpOnNeverReachesTheNextOne() = runTest { theSecondAttemptIsAnsweredWhole(Pool.BEFORE_HOLD, Takes.Whole) }

    @Test
    fun aRequestsContentIsSentWholeByTheAttemptAfterOneGivenUpOn() =
        runTest {
            val o = Origin()
            val again = RunsAgain()
            val call =
                async {
                    val ex = o.http.intercept(again).begin(Origin.POST)
                    ex.path("/")
                    ex.body(Bodies.PlainText, "the content")
                    ex.read(Bodies.Text)
                }
            runCurrent()
            assertTrue(o.open().written().endsWith("\r\n\r\nthe content"))
            again.first.cancel()
            runCurrent()
            val second = o.open()
            assertTrue(second.written().endsWith("\r\n\r\nthe content"))
            second.feed(Origin.ok("two"))
            assertEquals("two", call.await().value())
        }

    @Test
    fun anAttemptRunTwiceAtOnceIsRefused() =
        runTest {
            val o = Origin()
            val twice =
                object : Interceptor {
                    override suspend fun <R> intercept(
                        call: CallInfo,
                        attempt: Attempt<R>,
                    ): CallResult<R> {
                        val first = async { attempt.run() }
                        runCurrent()
                        assertFailsWith<AttemptRunning> { attempt.run() }
                        return first.await()
                    }
                }
            val call =
                async {
                    val ex = o.http.intercept(twice).begin(Origin.GET)
                    ex.path("/")
                    ex.read(Bodies.Text)
                }
            runCurrent()
            o.open().feed(Origin.ok("one"))
            assertEquals("one", call.await().value())
        }

    @Test
    fun aConnectionThatEndsAsItsNextCallIsAboutToWaitAnswersThatCall() =
        runTest {
            var stop: () -> Unit = {}
            val o =
                Origin(pause = { at ->
                    if (at == Pool.BEFORE_SUBMIT) stop()
                })
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.feed(Origin.ok("one"))
            first.await().value()
            stop = {
                stop = {}
                link.lose()
            }
            val second = async { o.get("/b") }
            runCurrent()
            assertEquals(1, o.net.waiting, "nothing was sent, so it goes out on a fresh connection")
            o.open().feed(Origin.ok("two"))
            assertEquals("two", second.await().value())
        }

    @Test
    fun whatALineSaysWithNoCallInExchangeIsRefusedAndCounted() =
        runTest {
            val o = Origin()
            val ex = o.http.begin(Origin.GET)
            ex.path("/a")
            val call = async { ex.read(Bodies.Text) }
            runCurrent()
            val conn = ex.conn as Conn
            val link = o.open()
            link.feed(Origin.ok("one"))
            call.await().value()
            assertEquals(0L, o.pool.refusedLate)
            conn.line.ended(End.PeerFinished, Fields.Empty)
            assertEquals(1L, o.pool.refusedLate)
            assertEquals(1, o.pool.idleCount(), "the connection is untouched")
        }

    @Test
    fun everyEventOfATurnThatIsOverIsRefusedAndCountedAndChangesNothingOfTheNext() =
        runTest {
            val o = Origin()
            val ex = o.http.begin(Origin.GET)
            ex.path("/a")
            check(o.pool.tryAcquire(ex, false) == Pool.GOT)
            val conn = ex.conn as Conn
            val r = Reception(o.pool, BufferFactory.managed(), 1024)
            val handler = FlowCollector<ReadBuffer> { }
            val over = r.begin(conn, ex.lease, handler, NoPieceHandler)
            r.settle(over, Reception.O_ENDED, End.WeFinished)
            r.finish(over).let { }
            assertTrue(r.isReusable)
            r.begin(conn, ex.lease, handler, NoPieceHandler)
            val before = o.pool.refusedLate
            val late = Counted()
            r.piece(over, late)
            assertEquals(1, late.released)
            r.settle(over, Reception.O_ANSWERED, End.PeerFinished)
            r.finish(over).let { }
            r.endStream(over, End.PeerFinished)
            assertEquals(before + 4, o.pool.refusedLate)
            assertEquals(Reception.O_NONE, r.outcome)
            assertEquals(0L, r.received)
            assertTrue(!r.stream.isEnded, "the next call's stream goes on")
            assertTrue(!r.isReusable, "and its turn is still the lane's")
        }

    private class Counted : ByteSegments {
        var released = 0
        override val bytes: ReadBuffer get() = ReadBuffer.EMPTY_BUFFER

        override fun release() {
            released++
        }
    }
}

private fun ReadBuffer.text(): String = readString(remaining())
