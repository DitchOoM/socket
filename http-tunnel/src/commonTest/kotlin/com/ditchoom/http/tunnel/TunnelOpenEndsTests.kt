@file:OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.tunnel

import com.ditchoom.http.Authority
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * An open answers its caller, and keeps nothing for one that left, whatever became of the scope its connection was to run in. The orders are
 * forced: the connection runs when the test's scheduler does, and a caller on [Stepped] when it is told to.
 */
class TunnelOpenEndsTests {
    /** Runs what was dispatched when told to. */
    private class Stepped : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = tasks.addLast(block)

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    private val request = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)
    private val memory = CountedMemory()
    private val link = ScriptedLink()
    private val thrown = ArrayList<Throwable>()

    private val callers = Stepped()

    private fun TestScope.settle() {
        runCurrent()
        callers.runAll()
        runCurrent()
    }

    private fun TestScope.scopeOfConnections() =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, bug -> thrown += bug })

    /** What [opening] came to once nothing is left to run; an open that still waits then waits for ever. */
    private fun TestScope.answerOf(opening: Deferred<TunnelOpen>): TunnelOpen {
        settle()
        val over = opening.isCompleted
        if (!over) opening.cancel()
        settle()
        assertTrue(over, "nobody is left to answer this open")
        return opening.getCompleted()
    }

    private fun assertClosedByUs(answer: TunnelOpen) {
        val why = assertIs<TunnelRefusal.Unavailable>(assertIs<TunnelOpen.Refused>(answer).why)
        assertIs<End.WeClosed>(why.failure)
    }

    @Test
    fun anHttp1OpenWhoseScopeHasEndedIsRefused() =
        runTest {
            val scope = scopeOfConnections()
            scope.cancel()
            val tunnels = Http1Tunnels(ScriptedTransport(link, memory), scope)
            assertClosedByUs(answerOf(async { tunnels.open(request) }))
            assertEquals(0, memory.outstanding)
        }

    @Test
    fun anHttp1OpenWhoseScopeEndsWhileItWaitsIsRefused() =
        runTest {
            val scope = scopeOfConnections()
            val opening = async { Http1Tunnels(ScriptedTransport(link, memory), scope).open(request) }
            runCurrent()
            scope.cancel()
            assertClosedByUs(answerOf(opening))
            assertEquals(0, memory.outstanding)
        }

    @Test
    fun anHttp1OpenWhoseTransportThrowsIsRefusedWithThat_andTheScopeHearsIt() =
        runTest {
            val bug = IllegalStateException("a bug in the pump")
            val broken =
                object : Transport by ScriptedTransport(link, memory) {
                    override suspend fun run(session: Driven): Failure = throw bug
                }
            val answer = answerOf(async { Http1Tunnels(broken, scopeOfConnections()).open(request) })
            val why = assertIs<TunnelRefusal.Unavailable>(assertIs<TunnelOpen.Refused>(answer).why)
            assertSame(bug, assertIs<End.Threw>(why.failure).cause)
            assertSame(bug, thrown.single())
        }

    @Test
    fun aCallerCancelledAsItsHttp1TunnelOpensLeavesNothingOpenAndNothingHeld() =
        runTest {
            val opening = async(callers) { Http1Tunnels(ScriptedTransport(link, memory), scopeOfConnections()).open(request) }
            callers.runAll()
            runCurrent()
            // The server switched, and its first bytes arrived; the caller has not run since.
            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\nhello")
            runCurrent()
            opening.cancel()
            settle()
            assertTrue(opening.isCancelled)
            assertTrue(link.clientWrites.isClosedForSend, "the connection is still open")
            assertEquals(0, memory.outstanding, "buffers nobody will give back")
        }

    @Test
    fun aCallerCancelledWhileItsHttp1RequestIsUnansweredLeavesNothingOpen() =
        runTest {
            val opening = async { Http1Tunnels(ScriptedTransport(link, memory), scopeOfConnections()).open(request) }
            runCurrent()
            opening.cancel()
            runCurrent()
            assertTrue(link.clientWrites.isClosedForSend, "the connection is still open")
            assertEquals(0, memory.outstanding, "buffers nobody will give back")
        }

    @Test
    fun everyHttp2OpenWhoseScopeHasEndedIsRefused() =
        runTest {
            val scope = scopeOfConnections()
            scope.cancel()
            val tunnels = Http2Tunnels(ScriptedTransport(link, memory), scope)
            assertClosedByUs(answerOf(async { tunnels.open(request) }))
            assertClosedByUs(answerOf(async { tunnels.open(request) }))
            assertEquals(0, memory.outstanding)
        }

    @Test
    fun anHttp2OpenWhoseScopeEndsBeforeTheDialBeginsIsRefused() =
        runTest {
            val scope = scopeOfConnections()
            val tunnels = Http2Tunnels(ScriptedTransport(link, memory), scope)
            val opening = async(callers) { tunnels.open(request) }
            // The dial is launched, and has not run.
            callers.runAll()
            scope.cancel()
            assertClosedByUs(answerOf(opening))
        }
}
