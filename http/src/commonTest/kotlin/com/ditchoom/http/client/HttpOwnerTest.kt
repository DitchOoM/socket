package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.BodySent
import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.RequestNotSent
import com.ditchoom.http.RequestUnfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.ownerOnTheTest
import com.ditchoom.testkit.testConfig
import com.ditchoom.transport.ScopeEnded
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The HTTP/1.1 client on its owner: one test per rule, on a scripted link and virtual time, each in a forced order. A call is
 * answered, cut, or never sent; the report names every request the end cut as [RequestUnfinished.NotSent] or
 * [RequestUnfinished.SentNoAck].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HttpOwnerTest {
    private fun unfinishedOf(report: ShutdownReport): HttpUnfinished =
        assertIs<HttpUnfinished>(assertIs<ShutdownReport.Incomplete>(report).unfinished.single())

    @Test
    fun aGracefulShutdownLetsTheCallUnderWayFinishRefusesNewOnesAndReportsClean() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "hello") }
            runCurrent()
            val link = o.open()
            assertEquals("POST /a HTTP/1.1", link.requestLine())
            val ending = async { o.http.shutdown(Shutdown.Graceful()) }
            runCurrent()
            assertFalse(ending.isCompleted, "the call under way is let finish")
            assertIs<RequestNotSent.ClientClosed>(o.get("/b").failure(), "a call made after the end began is refused")
            link.feed(Origin.ok("done"))
            assertEquals("done", call.await().value())
            runCurrent()
            link.flush()
            assertTrue(link.writtenHex().endsWith("|Finished|"), "the answered connection said its goodbye in order: ${link.writtenHex()}")
            assertFalse(ending.isCompleted, "it ends when the peer has answered the goodbye")
            link.finish()
            assertSame(ShutdownReport.Clean.Confirmed, ending.await())
            assertEquals(0, o.pool.lentCount())
        }

    @Test
    fun anIdleConnectionSaysItsGoodbyeInOrderWhenItsClientShutsDownGracefully() =
        runTest {
            val o = Origin(config = testConfig())
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            val ending = async { o.http.shutdown(Shutdown.Graceful()) }
            runCurrent()
            link.flush()
            assertTrue(link.writtenHex().endsWith("|Finished|"), "the goodbye is a FIN, not a reset: ${link.writtenHex()}")
            link.finish()
            assertSame(ShutdownReport.Clean.Confirmed, ending.await())
        }

    @Test
    fun anImmediateShutdownNamesARequestThatWasSentAndNotAnsweredAsSentNoAck() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "hello") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            val report = o.http.shutdown(Shutdown.Immediate)
            val unfinished = unfinishedOf(report)
            assertEquals(UnfinishedWhy.Immediate, unfinished.why)
            val sent = assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertEquals(1L, sent.id, "the first call of this client")
            assertEquals(5L, assertIs<BodySent.Counted>(sent.bodySent).bytes.inWholeBytes, "the whole of its content went to the link")
            assertTrue(link.isEnded)
            assertTrue(call.await().fold({ false }, { true }), "the caller answers with a failure, not a hang")
        }

    /** The owner took the client and waits for its call; the app's close gets in first. The owner's sum keeps what that first end left, once. */
    @Test
    fun anAppCloseThatWinsWhileTheOwnerEndsTheClientLeavesTheOwnerTheSameReportNotConfirmed() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "hello") }
            runCurrent()
            o.open().requestLine()
            val owners = async { o.owner.shutdown(Shutdown.Graceful()) }
            runCurrent()
            assertFalse(owners.isCompleted, "the owner waits for the call under way")
            val app = o.http.shutdown(Shutdown.Immediate)
            val first = unfinishedOf(app)
            assertIs<RequestUnfinished.SentNoAck>(first.requests.single())
            val owner = unfinishedOf(owners.await())
            assertEquals(
                first.requests.map { it.id },
                owner.requests.map { it.id },
                "the owner's sum has what the first end left, and not a Confirmed",
            )
            assertSame(app, o.http.shutdown(Shutdown.Graceful()), "and a later close of the app's")
            assertTrue(call.await().fold({ false }, { true }))
        }

    /** A response head proves only the head: a request whose content is still going out when the end cuts it is owed. */
    @Test
    fun aRequestAnsweredBeforeItsContentWasSentWholeIsStillOwedWhenTheEndCutsIt() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "x".repeat(4000)) }
            runCurrent()
            val link = o.net.open(200)
            link.requestLine()
            link.feed("HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\n")
            runCurrent()
            val unfinished = unfinishedOf(o.http.shutdown(Shutdown.Immediate))
            val sent = assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertEquals(0L, assertIs<BodySent.Counted>(sent.bodySent).bytes.inWholeBytes)
            call.await()
        }

    /** The server told the client to stop sending (its 413): the rest of the content is not owed. */
    @Test
    fun aRequestWhoseContentTheServerStoppedWithItsAnswerIsNotOwed() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "x".repeat(4000)) }
            runCurrent()
            val link = o.net.open(200)
            link.requestLine()
            link.feed("HTTP/1.1 413 Content Too Large\r\ncontent-length: 10\r\n\r\n")
            runCurrent()
            assertIs<ShutdownReport.Clean>(o.http.shutdown(Shutdown.Immediate))
            call.await()
        }

    @Test
    fun aRequestWhoseConnectionNeverCameUpIsNotSent() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.get("/a") }
            runCurrent()
            // Nobody answers the dial, so not one byte of the request can have left: the end gives the dial up and waits for nothing.
            val unfinished = unfinishedOf(o.http.shutdown(Shutdown.Immediate))
            val none = assertIs<RequestUnfinished.NotSent>(unfinished.requests.single())
            assertEquals(1L, none.id)
            assertTrue(call.await().fold({ false }, { true }))
        }

    @Test
    fun aRequestWhoseContentWaitsForRoomReportsTheHeadButNoContentSent() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "x".repeat(4000)) }
            runCurrent()
            // Room for the head and a piece of the content only: the content is handed to the link whole or not at all.
            o.net.open(200)
            val unfinished = unfinishedOf(o.http.shutdown(Shutdown.Immediate))
            val sent = assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertEquals(0L, assertIs<BodySent.Counted>(sent.bodySent).bytes.inWholeBytes)
            assertTrue(call.await().fold({ false }, { true }))
        }

    @Test
    fun aGracefulShutdownThatRunsOutOfTimeCutsTheCallAndSaysWhy() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/a", "hello") }
            runCurrent()
            o.open().requestLine()
            val ending = async { o.http.shutdown(Shutdown.Graceful(2.seconds)) }
            runCurrent()
            o.clock.advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            assertFalse(ending.isCompleted, "inside its limit")
            o.clock.advance(1.seconds.inWholeNanoseconds)
            runCurrent()
            val unfinished = unfinishedOf(ending.await())
            assertEquals(UnfinishedWhy.LimitReached, unfinished.why)
            assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertTrue(call.await().fold({ false }, { true }))
        }

    @Test
    fun anImmediateShutdownThatArrivesDuringAGracefulOneCutsTheIdleGoodbyesAtOnceAndSaysOvertaken() =
        runTest {
            val o = Origin(config = testConfig())
            val first = async { o.get("/a") }
            val second = async { o.post("/b", "hello") }
            runCurrent()
            val idleLink = o.open()
            val busyLink = o.open()
            assertEquals("GET /a HTTP/1.1", idleLink.requestLine())
            busyLink.requestLine()
            idleLink.feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            val graceful = async { o.http.shutdown(Shutdown.Graceful(60.seconds)) }
            runCurrent()
            idleLink.flush()
            assertTrue(idleLink.writtenHex().endsWith("|Finished|"), "the idle one said its goodbye and waits for the peer")
            assertFalse(idleLink.isEnded)
            val immediate = async { o.http.shutdown(Shutdown.Immediate) }
            runCurrent()
            // No virtual time passed: the goodbye wait of the idle link and the call under way were cut by the overtaking end.
            assertTrue(immediate.isCompleted, "the immediate end does not wait out the graceful limit")
            assertTrue(idleLink.isEnded)
            assertTrue(busyLink.isEnded)
            val report = immediate.await()
            assertSame(report, graceful.await(), "one end, one report")
            val unfinished = unfinishedOf(report)
            assertSame(UnfinishedWhy.Overtaken, unfinished.why)
            assertIs<RequestUnfinished.SentNoAck>(unfinished.requests.single())
            assertTrue(second.await().fold({ false }, { true }))
        }

    @Test
    fun aCallWaitingForAPermitWhenAnImmediateShutdownComesIsListedAsNotSent() =
        runTest {
            val o = Origin(maxConnections = 1, config = testConfig())
            val sent = async { o.post("/a", "hello") }
            runCurrent()
            o.open().requestLine()
            val waiting = async { o.get("/b") }
            runCurrent()
            assertEquals(1, o.net.dials, "the second call waits for the one permit")
            val unfinished = unfinishedOf(o.http.shutdown(Shutdown.Immediate))
            val byId = unfinished.requests.associateBy { it.id }
            assertEquals(2, byId.size, "${unfinished.requests}")
            assertIs<RequestUnfinished.SentNoAck>(byId.getValue(1L))
            assertIs<RequestUnfinished.NotSent>(byId.getValue(2L), "it never left: safe to send again")
            assertTrue(sent.await().fold({ false }, { true }))
            assertTrue(waiting.await().fold({ false }, { true }), "and its caller got a typed failure")
        }

    @Test
    fun aCallWaitingForAPermitWhenAGracefulLimitPassesIsListedAsNotSent() =
        runTest {
            val o = Origin(maxConnections = 1, config = testConfig())
            val sent = async { o.post("/a", "hello") }
            runCurrent()
            o.open().requestLine()
            val waiting = async { o.get("/b") }
            runCurrent()
            val ending = async { o.http.shutdown(Shutdown.Graceful(2.seconds)) }
            runCurrent()
            o.clock.advance(2.seconds.inWholeNanoseconds)
            runCurrent()
            val unfinished = unfinishedOf(ending.await())
            assertSame(UnfinishedWhy.LimitReached, unfinished.why)
            val byId = unfinished.requests.associateBy { it.id }
            assertIs<RequestUnfinished.SentNoAck>(byId.getValue(1L))
            assertIs<RequestUnfinished.NotSent>(byId.getValue(2L))
            assertTrue(sent.await().fold({ false }, { true }))
            assertTrue(waiting.await().fold({ false }, { true }))
        }

    @Test
    fun aCallerThatCancelsHalfWayThroughItsUploadClosesTheConnectionAndTheNextCallDialsAnother() =
        runTest {
            val o = Origin(config = testConfig())
            val call = async { o.post("/up", "x".repeat(4000)) }
            runCurrent()
            val link = o.net.open(200)
            assertEquals("POST /up HTTP/1.1", link.requestLine())
            call.cancel()
            runCurrent()
            assertTrue(link.isEnded, "answer 4: HTTP/1.1 has nothing smaller than the connection to end")
            assertEquals(0, o.pool.lentCount())
            val next = async { o.get("/b") }
            runCurrent()
            assertEquals(2, o.net.dials, "the cut connection is not reused")
            val fresh = o.open()
            assertEquals("GET /b HTTP/1.1", fresh.requestLine())
            fresh.feed(Origin.ok("ok"))
            assertEquals("ok", next.await().value())
        }

    @Test
    fun anOwnersShutdownEndsItsClientsAndLaterCallsAnswerThatTheOwnerEnded() =
        runTest {
            val o = Origin(config = testConfig())
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            assertEquals(1, o.pool.idleCount())
            link.finish()
            assertSame(ShutdownReport.Clean.Confirmed, o.owner.shutdown(Shutdown.Graceful()))
            val late = o.get("/b").failure()
            assertIs<ScopeEnded>(
                assertIs<RequestNotSent.NoConnection>(late).why,
                "the owner ended: this call fails the way every open on it does",
            )
        }

    @Test
    fun aClientMadeOnAnOwnerThatAlreadyEndedFailsEveryCall() =
        runTest {
            val owner = ownerOnTheTest()
            owner.shutdown()
            val clock =
                com.ditchoom.sansio.testkit
                    .VirtualClock()
            val http =
                owner.http(
                    com.ditchoom.sansio.testkit
                        .VirtualTransport(clock),
                    com.ditchoom.http.Origin
                        .Http("example.test"),
                    BufferFactory.managed(),
                )
            val ex = http.begin(Origin.GET)
            ex.path("/a")
            assertIs<ScopeEnded>(assertIs<RequestNotSent.NoConnection>(BuiltRequest(ex).read(Bodies.Text).failure()).why)
        }

    @Test
    fun aShutdownOfOneClientLeavesItsOwnerAndTheOtherClientsAlone() =
        runTest {
            val clock =
                com.ditchoom.sansio.testkit
                    .VirtualClock()
            val owner = ownerOnTheTest()
            val net =
                com.ditchoom.sansio.testkit
                    .VirtualTransport(clock)
            val unconfined = HttpSettings.Default.withDispatcher(kotlinx.coroutines.Dispatchers.Unconfined)
            val one =
                owner.http(
                    net,
                    com.ditchoom.http.Origin
                        .Http("one.test"),
                    BufferFactory.managed(),
                    unconfined,
                )
            val two =
                owner.http(
                    net,
                    com.ditchoom.http.Origin
                        .Http("two.test"),
                    BufferFactory.managed(),
                    unconfined,
                )
            assertSame(ShutdownReport.Clean.Confirmed, one.shutdown(Shutdown.Immediate))
            val call = async { Origin.get(two, "/b") }
            runCurrent()
            val link = net.open()
            link.requestLine()
            link.feed(Origin.ok("two"))
            assertEquals("two", call.await().value())
            link.finish()
            assertSame(ShutdownReport.Clean.Confirmed, owner.shutdown(Shutdown.Graceful()))
        }
}
