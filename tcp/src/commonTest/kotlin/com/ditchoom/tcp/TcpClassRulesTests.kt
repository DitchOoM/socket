@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.End
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.FakeTcpConnection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.dialEnd
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** The rules of the [TcpConnection] class itself, on engines made in memory: each test is red when its rule is broken. */
class TcpClassRulesTests {
    /** An engine whose connect fails after it opened, and which says when it was closed. */
    private class FailsHalfWay(
        val inner: MockTcpClientConnection,
    ) : TcpClientEngine by inner {
        var closed = 0
            private set

        override suspend fun open(to: Dial) {
            inner.open(to)
            throw TransportException(ClosedFault.Closed)
        }

        override suspend fun close() {
            closed++
            inner.close()
        }
    }

    @Test
    fun aDialThatFailsHalfWayAnswersNoConnectionAndClosesWhatItOpened() =
        runTest {
            val engine = FailsHalfWay(MockTcpClientConnection())
            val answer = engine.opened(Dial("example.test", 7)) { dialEnd(it, Dialed.Target(Dial("example.test", 7))) }
            answer.fold({ fail("a connection that failed half way was handed out: $it") }, { })
            assertEquals(1, engine.closed, "closed once, by the dial")
        }

    @Test
    fun aDialThatSucceedsAnswersOnlyAnOpenConnection() =
        runTest {
            val mock = MockTcpClientConnection()
            val answer = mock.opened(Dial("example.test", 7)) { error("not expected: $it") }
            val connection = answer.fold({ it }, { fail("not opened: $it") })
            assertSame(TcpConnectionLife.Open, connection.life())
        }

    @Test
    fun lifeIsTheOnlyWordOnWhetherTheConnectionIsOpen() =
        runTest {
            val fake = FakeTcpConnection()
            val connection = fake.connection
            assertSame(TcpConnectionLife.Open, connection.life())
            // The peer finishing ends only the peer's direction: this side is open until it closes.
            fake.finish()
            assertSame(TcpConnectionLife.Open, connection.life())
            connection.abort()
            val ended = assertIs<TcpConnectionLife.Ended>(connection.life())
            assertIs<End.WeClosed>(ended.end)
        }

    @Test
    fun anEngineThatSaysNothingBeyondReadingAndWritingSaysSoInAllThreeParts() {
        val bare = FakeTcpConnection().given
        assertSame(EnginePart.No, bare.progress)
        assertSame(EnginePart.No, bare.leaves)
        assertSame(EnginePart.No, bare.loop)
        val progress =
            object : SendProgress {
                override suspend fun sendProgress(): Long = 0L
            }
        val sending = EngineGiven.sendingProgress(progress)
        assertTrue(sending.progress is EnginePart.By, "the part it says it has")
        assertSame(EnginePart.No, sending.leaves, "nothing it does not say")
        assertSame(EnginePart.No, sending.loop)
    }
}
