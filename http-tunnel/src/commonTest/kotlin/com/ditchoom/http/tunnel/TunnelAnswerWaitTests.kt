@file:OptIn(
    ExperimentalCoroutinesApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.http.tunnel

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.Authority
import com.ditchoom.http.Origin
import com.ditchoom.http.OriginParse
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseLost
import com.ditchoom.http.h2.client.Http2Options
import com.ditchoom.http.h2.client.connectHttp2
import com.ditchoom.http.tunnel.testkit.Http2Peer
import com.ditchoom.http.tunnel.testkit.ScriptedLink
import com.ditchoom.http.tunnel.testkit.ScriptedTransport
import com.ditchoom.io.Deadline
import com.ditchoom.io.testkit.wait.Documented
import com.ditchoom.io.testkit.wait.PeerScript
import com.ditchoom.io.testkit.wait.Reads
import com.ditchoom.io.testkit.wait.ReadsStop
import com.ditchoom.io.testkit.wait.Tie
import com.ditchoom.io.testkit.wait.WaitAnswer
import com.ditchoom.io.testkit.wait.WaitReader
import com.ditchoom.io.testkit.wait.WaitRule
import com.ditchoom.io.testkit.wait.WaitSubject
import com.ditchoom.io.testkit.wait.WaitSuite
import com.ditchoom.io.testkit.wait.WaitWire
import com.ditchoom.io.testkit.wait.handClock
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.sansio.Transport
import com.ditchoom.transport.ConnectionScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private fun ascii(text: String): List<Int> = text.map { it.code }

private fun bufferOf(bytes: List<Int>): ReadBuffer {
    val b = BufferFactory.managed().allocate(bytes.size.bytes)
    for (byte in bytes) b.writeByte(byte.toByte())
    b.resetForRead()
    return b
}

private val upgrade: TunnelRequest = TunnelRequest.Upgrade(Authority("example.com"), RequestTarget("/chat"), ProtocolName.WebSocket)

private fun TunnelOpen.asAnswer(): WaitAnswer =
    when (this) {
        is TunnelOpen.Opened -> WaitAnswer.Answered(listOf(1)).also { stream.abort() }
        is TunnelOpen.Refused -> {
            val refusal = why
            val passed =
                refusal is TunnelRefusal.Unavailable &&
                    (refusal.failure is DeadlinePassed || refusal.failure is ResponseLost.NoAnswer.WaitPassed)
            if (passed) WaitAnswer.Passed else WaitAnswer.Ended("$refusal")
        }
    }

/** The answer to a tunnel asked for: the wait is the opener's own, [ANSWER_WAIT] or the one it was given, from the request going out. */
internal abstract class TunnelAnswerWait(
    protected val answerWait: Deadline = ANSWER_WAIT,
) : WaitSubject {
    override val rule = WaitRule.OneEndInAll
    override val deadline = answerWait.toDuration()
    override val reads = Reads.OnePerConnection
    override val readsStop =
        ReadsStop.Cannot(
            "not asked yet: the rig drives the machine without a lane that can hold its receive chunks (open item of the starved-reads work)",
        )
    override val tie = Tie.DeadlineFirst

    abstract val request: TunnelRequest

    abstract fun opener(
        transport: Transport,
        scope: CoroutineScope,
    ): TunnelOpener

    /** The peer's part before the answer. */
    open fun greets(
        link: ScriptedLink,
        scope: CoroutineScope,
    ) = Unit

    /** What the peer owes the client's own opening, besides the answer. */
    open val owed: List<Int> = emptyList()

    override fun TestScope.open(script: PeerScript): WaitReader {
        val scope = this
        return WaitReader { _ ->
            val link = ScriptedLink()
            val tunnels = opener(ScriptedTransport(link, clock = handClock()), backgroundScope)
            val opening = scope.async { tunnels.open(request) }
            greets(link, backgroundScope)
            scope.runCurrent()
            if (owed.isNotEmpty()) link.peerSends(bufferOf(owed))
            script.playInto(scope) { link.peerSends(bufferOf(it)) }
            opening.await().asAnswer()
        }
    }
}

private val interim1 = mapOf("interim head" to ascii("HTTP/1.1 103 Early Hints\r\n\r\n"))

private val http1Words =
    Documented.Stated(
        "Http1Tunnels",
        "Once the request is on its way the answer has [answerWait] in all, whatever interim answers or parts of a head come",
    )

internal class H1UpgradeAnswerWait(
    answerWait: Deadline = ANSWER_WAIT,
) : TunnelAnswerWait(answerWait) {
    override val name = "HTTP/1.1 tunnel, answer to an Upgrade ($answerWait)"
    override val documented = http1Words
    override val request = upgrade
    override val wire =
        WaitWire(
            answer = ascii("HTTP/1.1 101 S\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n"),
            content = listOf(1),
            nothing = interim1,
        )

    override fun opener(
        transport: Transport,
        scope: CoroutineScope,
    ) = Http1Tunnels(transport, scope, answerWait = answerWait)
}

class H1UpgradeAnswerWaitTests : WaitSuite(H1UpgradeAnswerWait())

class H1UpgradeOwnAnswerWaitTests : WaitSuite(H1UpgradeAnswerWait(Deadline.Within(40.seconds)))

internal object H1ConnectAnswerWait : TunnelAnswerWait() {
    override val name = "HTTP/1.1 tunnel, answer to a CONNECT"
    override val documented = http1Words
    override val request = TunnelRequest.Connect(Authority("example.com:443"))
    override val wire = WaitWire(answer = ascii("HTTP/1.1 200 OK\r\n\r\n"), content = listOf(1), nothing = interim1)

    override fun opener(
        transport: Transport,
        scope: CoroutineScope,
    ) = Http1Tunnels(transport, scope)
}

class H1ConnectAnswerWaitTests : WaitSuite(H1ConnectAnswerWait)

internal open class H2TunnelAnswerWait(
    answerWait: Deadline = ANSWER_WAIT,
) : TunnelAnswerWait(answerWait) {
    override val name = "HTTP/2 tunnel, answer to an extended CONNECT ($answerWait)"
    override val documented =
        Documented.Stated("Http2Tunnels", "Once the stream is open the server's answer has the opener's `answerWait` in all")
    override val request = upgrade

    // HEADERS on stream 1 with END_HEADERS: `:status 200`, and `:status 103` for the interim head.
    override val wire =
        WaitWire(
            answer = listOf(0, 0, 1, 1, 4, 0, 0, 0, 1, 0x88),
            content = listOf(1),
            nothing =
                mapOf(
                    "interim head" to listOf(0, 0, 5, 1, 4, 0, 0, 0, 1, 0x08, 3, '1'.code, '0'.code, '3'.code),
                    "PING" to listOf(0, 0, 8, 6, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8),
                    "unknown frame" to listOf(0, 0, 0, 0xFA, 0, 0, 0, 0, 0),
                ),
        )

    override fun opener(
        transport: Transport,
        scope: CoroutineScope,
    ): TunnelOpener = Http2Tunnels(transport, scope, answerWait = answerWait)

    // The acknowledgement of the client's SETTINGS, without which the client ends the connection.
    override val owed = listOf(0, 0, 0, 4, 1, 0, 0, 0, 0)

    // Its SETTINGS enable the method; the rest is the script's.
    override fun greets(
        link: ScriptedLink,
        scope: CoroutineScope,
    ) {
        Http2Peer(link, scope)
    }
}

class H2TunnelAnswerWaitTests : WaitSuite(H2TunnelAnswerWait())

class H2TunnelOwnAnswerWaitTests : WaitSuite(H2TunnelAnswerWait(Deadline.Within(40.seconds)))

/** On a connection of the app's whose calls have a read policy of their own: the tunnel's answer has the opener's wait all the same. */
class H2TunnelOnAConnectionAnswerWaitTests :
    WaitSuite(
        object : H2TunnelAnswerWait() {
            override val name = "HTTP/2 tunnel on a connection with a read policy of 5 s, answer to an extended CONNECT"

            override fun opener(
                transport: Transport,
                scope: CoroutineScope,
            ): TunnelOpener =
                object : TunnelOpener {
                    override suspend fun open(request: TunnelRequest): TunnelOpen {
                        val options =
                            Http2Options.Default
                                .withReadPolicy(Deadline.Within(5.seconds))
                                .withDispatcher(scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
                        val origin = (Origin.parse("https://example.com") as OriginParse.Parsed).origin
                        val connection = ConnectionScope(scope).connectHttp2(transport, origin, options).fold({ it }, { error("$it") })
                        return Http2Tunnels(connection, scope).open(request)
                    }

                    override suspend fun close() = Unit
                }
        },
    )

class TunnelAnswerLateTests {
    /** The open that gave up leaves nothing: its connection is closed and what had come of the head went back. */
    @Test
    fun anOpenThatWaitedItsTimeKeepsNothing() =
        runTest {
            val memory = CountedMemory()
            val link = ScriptedLink()
            val opening = async { Http1Tunnels(ScriptedTransport(link, memory, handClock()), backgroundScope).open(upgrade) }
            runCurrent()
            link.peerSends("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgr")
            assertEquals(WaitAnswer.Passed, opening.await().asAnswer())
            runCurrent()
            assertTrue(link.clientWrites.isClosedForSend, "the connection is still open")
            link.peerSends("ade\r\nUpgrade: websocket\r\n\r\nhello")
            runCurrent()
            assertEquals(0, memory.outstanding)
            assertEquals(15.seconds, ANSWER_WAIT.toDuration())
            assertEquals(15.seconds, testScheduler.currentTime.let { with(Duration) { it.milliseconds } })
        }
}
